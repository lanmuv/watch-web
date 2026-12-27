package com.wristweb.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.wristweb.Clock
import com.wristweb.Colors
import com.wristweb.Crown
import com.wristweb.InputPage
import com.wristweb.Lifetime
import com.wristweb.Prompts
import com.wristweb.R
import com.wristweb.Results
import com.wristweb.RoundList
import com.wristweb.Scrollable
import com.wristweb.Voice
import com.wristweb.WebFrame
import com.wristweb.dp
import com.wristweb.kernel.Document
import com.wristweb.kernel.Engine
import com.wristweb.kernel.Page
import com.wristweb.kernel.PageSource
import com.wristweb.kernel.Plugins
import com.wristweb.kernel.Profile
import com.wristweb.kernel.main
import com.wristweb.pill
import org.mozilla.geckoview.BasicSelectionActionDelegate
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 浏览器。底下是网页，上面盖着一层层的列表页（首页、菜单、设置……）。
 * 对外只接受 http/https 网址，不返回任何结果。
 */
internal class BrowserActivity : Activity(), Plugins.Host {

    internal lateinit var library: Library
    /** 要读文件，读完以前 [ready] 是 false，这时界面上只有「正在打开」 */
    internal lateinit var tabs: Tabs
    internal lateinit var offline: Offline
    private lateinit var root: FrameLayout
    private lateinit var clock: Clock

    /** 盖在网页上面的页面，最后一个在最上面。[build] 用来刷新内容 */
    private class Layer(val build: () -> View, var view: View, val home: Boolean = false)

    private val layers = ArrayList<Layer>()
    private var homeIndex = 1

    /** 正在看的标签页，离线网页和图片不算标签页，这时为 null */
    private var tab: Tab? = null
    private var frame: WebFrame? = null
    private var page: Page? = null

    private var address = ""
    private var pageTitle = ""
    private var loading = false
    private var progress = 0
    private var canGoBack = false
    private var canGoForward = false
    /** 这次加载出错了，不记进历史 */
    private var failed = false
    private var desktop = false
    /** 设置变了，回到网页时要重新打开 */
    private var stale = false
    private var finding = false
    /** 正在读当前网页的内容，准备存成离线网页，这时还不能离开 */
    private var capturing = false

    internal val results = Results(this)
    /** 开着的无痕标签页，只有一个，不在 [tabs] 里 */
    internal val privateTab get() = tab?.takeIf { it.private && page?.closed == false }

    private var ready = false
    /** 读完标签页以后要打开的：别的应用给的网址，或者上次正在看的标签页 */
    private var pending: String? = null
    private var lastTab = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Colors.load(this)
        Crown.load(this)
        library = Library(this)
        offline = Offline(File(filesDir, "offline"))
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        clock = Clock(this)
        root.addView(clock, FrameLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.13f).toInt()))
        setContentView(root)
        val opening = TextView(this).apply {
            text = "正在打开…"
            textSize = 14f
            setTextColor(Colors.DIM)
            gravity = Gravity.CENTER
        }
        root.addView(opening, 0)
        pending = if (savedInstanceState == null) intent.webAddress() else savedInstanceState.getString(PENDING)
        lastTab = savedInstanceState?.getLong(TAB) ?: 0
        val app = applicationContext
        // 排在上一个界面没写完的标签页后面
        disk.execute {
            Downloads.cleanUp(app)
            offline.cleanUp()
            val tabs = Tabs(File(app.filesDir, "tabs.json"), disk) { main.post(::warnUnsaved) }
            main.post {
                if (isDestroyed) return@post
                this.tabs = tabs
                ready = true
                root.removeView(opening)
                showHome()
                val url = pending
                val last = tabs.find(lastTab)
                pending = null
                if (url != null) openInTab(url) else if (last != null) show(last)
                if (savedInstanceState == null && intent.action == DownloadService.SHOW_DOWNLOADS) push { downloadsPage() }
                checkUpdate()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (ready && intent.action == DownloadService.SHOW_DOWNLOADS) return push { downloadsPage() }
        val url = intent.webAddress() ?: return
        if (ready) openInTab(url) else pending = url
    }

    private fun Intent.webAddress() = dataString?.takeIf { action == Intent.ACTION_VIEW && Address.isWeb(it) }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!ready) {
            outState.putLong(TAB, lastTab)
            outState.putString(PENDING, pending)
        } else if (!atHome) {
            tab?.takeIf { !it.private }?.let { outState.putLong(TAB, it.id) }
        }
    }

    override fun onStart() {
        super.onStart()
        Lifetime.hold(this)
        // 不在前台时插件弹不出询问，一律当作不允许
        Plugins.host = this
        Plugins.setActive(true)
        applyLook()
    }

    override fun onStop() {
        super.onStop()
        remember()
        // 这几样对所有网页生效，不看浏览器时还原，不影响别的应用读网页
        Engine.setLook(1f, dark = false)
        Plugins.setActive(false)
        if (Plugins.host === this) Plugins.host = null
        // 放到后台一阵子就退出，再打开时恢复标签页
        Lifetime.release(this, this, delay = if (isFinishing) 15_000 else 180_000)
    }

    override fun onDestroy() {
        closePage()
        super.onDestroy()
    }

    internal fun applyLook() = Engine.setLook(library.fontScale, library.dark)

    private var warned = false

    /** 每次保存都会失败，只说一次 */
    private fun warnUnsaved() {
        if (warned || isDestroyed) return
        warned = true
        toast("手表存储满了或者写不进去，标签页没有保存")
    }

    internal fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) = results.deliver(requestCode, resultCode, data)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) = Unit

    // ---- 新版提示 ----

    /** 每天最多查一次。查到了等回到首页再说，不打断正在看的网页 */
    private fun checkUpdate() {
        val now = System.currentTimeMillis()
        if (!library.remindUpdate || !Updater.dueForCheck(library.updateChecked, now)) return
        Updater.check { found ->
            if (found.isFailure || isDestroyed) return@check
            library.updateChecked = now
            release = found
            remindUpdate()
        }
    }

    /** 同一个版本只提示一次，之后在首页的菜单里看得到 */
    private fun remindUpdate() {
        val found = newRelease() ?: return
        if (!atHome || layers.size != 1 || !library.remindUpdate || library.updateSeen >= found.code) return
        library.updateSeen = found.code
        confirm("浏览器有新版 ${found.name}", found.notes.take(80), "去更新", then = { push { updatePage() } }) {}
    }

    // ---- 标签页 ----

    internal fun openInTab(url: String) = show(tabs.open(url, ::onEvicted))

    /** 不留历史、不保存登录，离开它去看别的标签页就清除 */
    internal fun openPrivate(url: String) = show(Tab(-1, url, "", private = true))

    internal fun restoreTab(tab: Tab) = show(tabs.restore(tab, ::onEvicted))

    private fun onEvicted(tab: Tab) = toast("标签页最多 ${Tabs.MAX} 个，最久没看的「${name(tab)}」已关掉，可以在「标签页」里恢复")

    internal fun name(tab: Tab) = tab.title.ifBlank { Address.host(tab.url) }

    internal fun show(tab: Tab) {
        tabs.touch(tab)
        val alive = this.tab === tab && page?.closed == false && !stale
        clearLayers()
        if (alive) return setCovered(false)
        display(PageSource(if (tab.private) Profile.PRIVATE else Profile.BROWSER, tab.url, options = library.options, state = tab.state), tab)
    }

    internal fun closeTab(tab: Tab) {
        if (this.tab === tab) closePage()
        tabs.close(tab)
    }

    /** [onDone] 不在主线程，参数是出错原因，成功时为 null */
    internal fun closeAllTabs(onDone: (Throwable?) -> Unit) {
        closePage()
        tabs.clear(onDone)
    }

    /** 不在主线程做完 [work] 再执行 [onDone]。界面已经关掉的话就不执行了 */
    internal fun <T> background(work: () -> T, onDone: (Result<T>) -> Unit) = disk.execute {
        val result = runCatching(work)
        main.post { if (!isDestroyed) onDone(result) }
    }

    internal fun openOffline(page: Offline.Saved) = read(page.file, page.title) { open(Document(it, Page.HTML), page.title) }

    /** 大文件要读一会儿，这时可以返回，返回后就不打开了 */
    private fun read(file: File, title: String, onDone: (ByteArray) -> Unit) {
        val view = list(title) { note("正在读取…") }
        var left = false
        view.onRemoved { left = true }
        push { view }
        background({ file.readBytes() }) { result ->
            if (left) return@background
            result.onSuccess(onDone).onFailure {
                remove(view)
                toast(if (file.exists()) "「$title」读不出来：${it.message}" else "「$title」的文件已经不在了")
            }
        }
    }

    private fun open(document: Document, title: String) {
        clearLayers()
        display(PageSource(Profile.BROWSER, "about:blank", options = library.options, document = document), null)
        pageTitle = title
        showTitle()
    }

    /** 图片和文字自己显示，安装包交给系统安装器，其他交给别的应用 */
    internal fun openFile(file: File) {
        val mime = Downloads.mime(file)
        when {
            !file.exists() -> {
                toast("这个文件已经不在了")
                refresh()
            }
            (mime.startsWith("image/") || mime == "text/plain") && file.length() < 10 shl 20 ->
                read(file, file.name) { open(Document(it, if (mime == "text/plain") "$mime;charset=utf-8" else mime), file.name) }
            mime == APK -> if (!Downloads.install(this, file)) toast("允许安装后，再点一次文件")
            !Downloads.openWith(this, file) -> toast("手表上没有能打开这种文件的应用")
        }
    }

    /** 记下当前标签页的位置 */
    private fun remember() {
        if (!ready) return
        val tab = tab
        val page = page
        val url = if (page != null && Address.isWeb(page.url)) page.url else tab?.url.orEmpty()
        if (tab != null && page != null) {
            if (tab.private) tab.url = url
            else tabs.update(
                tab,
                url = url,
                title = pageTitle.ifBlank { tab.title },
                state = page.state(),
            )
        }
        tabs.save()
    }

    private fun closePage() {
        remember()
        if (capturing) {
            capturing = false
            toast("离开了网页，没有保存成离线网页")
        }
        page?.let { Plugins.setCurrent(it.session, false) }
        page?.close()
        frame?.let(root::removeView)
        page = null
        frame = null
        tab = null
    }

    /** 设置变了，下次看这个标签页时重新打开 */
    internal fun reopen() {
        stale = true
    }

    internal fun recolor() {
        frame?.let(::pageButtons)
    }

    private fun display(source: PageSource, tab: Tab?) {
        closePage()
        val frame = WebFrame(this)
        frame.fits = library.fitCorners
        val page = Page(this, source, background = false)
        this.tab = tab
        this.frame = frame
        this.page = page
        address = source.url
        pageTitle = tab?.title.orEmpty()
        desktop = source.options.desktop
        loading = false
        failed = false
        stale = false
        canGoBack = false
        canGoForward = false
        frame.title.setOnClickListener { if (this.tab != null) askAddress(address, newTab = false) }
        pageButtons(frame)
        root.addView(frame, 0)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        var before = "" to ""
        page.onLoading = { on ->
            loading = on
            progress = 0
            if (on) {
                failed = false
                before = page.url to pageTitle
                if (tab != null) pageTitle = ""
                frame.onPageStarted()
            } else {
                if (tab != null) address = page.url
                // 点了下载链接，网页其实没变
                if (pageTitle.isEmpty() && before.first == page.url) pageTitle = before.second
                // 网页没有标题时也记一条
                record()
            }
            showTitle()
        }
        page.onShown = frame::onPageShown
        page.onProgress = {
            progress = it
            showTitle()
        }
        page.onTitle = {
            if (tab != null) {
                address = page.url
                pageTitle = it
                showTitle()
                if (!loading) record()
            }
        }
        page.onNavigate = { url ->
            when {
                // 附加组件网站上的安装链接
                url.startsWith("https://addons.mozilla.org/", true) && url.substringBefore('?').endsWith(".xpi") -> {
                    installPlugin(url)
                    true
                }
                // 离线网页里的链接另开标签页，不和离线内容混在一起
                tab == null && Address.isWeb(url) -> {
                    root.post { if (!isDestroyed) openInTab(url) }
                    true
                }
                else -> false
            }
        }
        page.onBackState = { canGoBack = it }
        page.onForwardState = { canGoForward = it }
        page.onFullScreen = frame::setFullScreen
        page.onLongPress = ::linkMenu
        page.onDownload = ::askDownload
        page.onError = { reason ->
            loading = false
            failed = true
            // 内核崩溃或内存不够时窗口已经关了，刷新时重新开一个
            if (!page.session.isOpen) page.close()
            showTitle()
            if (tab == null) frame.showError(reason, "回首页" to ::showHome)
            else frame.showError(reason, "重试" to ::reload, "回首页" to ::showHome)
        }
        page.session.promptDelegate = Prompts(this, results)
        // 长按选中文字后的菜单里也列出别的应用，比如「问腕上AI」
        page.session.selectionActionDelegate = Selecting().apply { enableExternalActions(true) }
        page.open()
        applyLook()
        Engine.whenInstalled {
            if (page.closed) return@whenInstalled
            frame.web.setSession(page.session)
            Plugins.setCurrent(page.session, true)
        }
        showTitle()
    }

    /** 长按链接时内核也会顺手选中文字，这时要的是链接菜单，选字的菜单不能再浮在上面 */
    private inner class Selecting : BasicSelectionActionDelegate(this) {
        override fun onShowActionRequest(session: GeckoSession, selection: GeckoSession.SelectionActionDelegate.Selection) {
            if (layers.isEmpty()) super.onShowActionRequest(session, selection) else selection.unselect()
        }
    }

    private fun pageButtons(frame: WebFrame) {
        finding = false
        frame.setButtons(
            WebFrame.BarButton("返回", Colors.SURFACE, Color.WHITE) { onBackPressed() },
            WebFrame.BarButton("菜单", Colors.accent, Colors.onAccent) { push { pageMenu() } },
        )
    }

    private fun record() {
        if (!failed && tab?.private == false && Address.isWeb(address)) library.visit(Bookmark(address, pageTitle.ifBlank { Address.host(address) }))
    }

    private fun showTitle() {
        frame?.title?.text = (if (tab?.private == true) "无痕 · " else "") + pageTitle.ifBlank { Address.host(address) }
        frame?.setProgress(if (loading) progress else null)
    }

    /** 网页被列表页盖住时停下来，省电也不出声 */
    private fun setCovered(on: Boolean) {
        frame?.visibility = if (on) View.GONE else View.VISIBLE
        page?.session?.takeIf { it.isOpen }?.setActive(!on)
        if (on) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---- 网页菜单 ----

    private fun pageMenu(): View {
        val page = page
        return list(pageTitle.ifBlank { Address.host(address) }) {
            if (page == null || tab == null) return@list item("回到首页", icon = R.drawable.ic_home) { showHome() }
            if (loading) item("停止加载", icon = R.drawable.ic_close) { clearLayers(); page.session.stop() }
            else item("刷新", icon = R.drawable.ic_refresh) { clearLayers(); reload() }
            if (tab?.private == true) item("关闭无痕标签页", "登录和记录一起清除", R.drawable.ic_private) { closePrivate() }
            item("标签页", "${tabs.all.size} 个", R.drawable.ic_tab) { push { tabsPage() } }
            if (canGoForward) item("前进", icon = R.drawable.ic_arrow_forward) { clearLayers(); page.session.goForward() }
            item(if (library.isFavorite(address)) "取消收藏" else "收藏", icon = R.drawable.ic_star) {
                library.toggleFavorite(Bookmark(address, pageTitle.ifBlank { Address.host(address) }))
                refresh()
            }
            item("搜索或输入网址", icon = R.drawable.ic_search) { askAddress(address, newTab = false) }
            item("复制网址", icon = R.drawable.ic_content_copy) { copy(address) }
            if (Address.isPublic(address)) item("用手机接着看", "手机扫码打开", R.drawable.ic_qr_code) { push { phonePage(address) } }
            askAi(address, pageTitle)?.let { ask -> item("问腕上AI", "总结或者解释这个网页", R.drawable.ic_ai) { startActivity(ask) } }
            item("网页范围", if (library.fitCorners) "完整显示四个角" else "宽一点", R.drawable.ic_fit_screen) {
                choose("网页范围", listOf(false to "宽一点", true to "完整显示四个角"), library.fitCorners, "角落里的按钮点不到时，选「完整显示四个角」") {
                    library.fitCorners = it
                    frame?.fits = it
                    clearLayers()
                }
            }
            item("页内查找", icon = R.drawable.ic_find_in_page) { askText("要找的文字", "", "查找", ::find) }
            item("保存离线网页", icon = R.drawable.ic_download_for_offline) { clearLayers(); saveOffline() }
            item("网页字号", fontLabel(), R.drawable.ic_format_size) { chooseFont() }
            item("网页版本", if (desktop) "电脑版" else "手机版", R.drawable.ic_desktop_windows) {
                choose("网页版本", listOf(false to "手机版", true to "电脑版"), desktop) {
                    clearLayers()
                    if (it == desktop) return@choose
                    desktop = it
                    page.setDesktop(it)
                    reload()
                }
            }
            item("插件", icon = R.drawable.ic_extension) { openPlugins() }
            item("设置", icon = R.drawable.ic_settings) { push { settingsPage() } }
            item("回到首页", icon = R.drawable.ic_home) { homeIndex = 1; showHome() }
        }
    }

    private fun reload() {
        val page = page ?: return
        when {
            // 窗口没了，或者启动内核时就失败了，刷新没有用
            page.closed || !page.loaded || !page.session.isOpen -> tab?.let {
                page.close()
                show(it)
            }
            failed -> page.navigate(address)
            else -> page.session.reload()
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
        clearLayers()
        toast("已复制")
    }

    internal fun fontLabel() = FONTS.minBy { kotlin.math.abs(it.first - library.fontScale) }.second

    internal fun chooseFont() = choose("网页字号", FONTS, FONTS.first { it.second == fontLabel() }.first) {
        library.fontScale = it
        applyLook()
    }

    /** 选一项，选完回到上一页。设置都这样改，点一下就切换的话容易误触 */
    internal fun <T> choose(title: String, options: List<Pair<T, String>>, current: T, note: String? = null, onPick: (T) -> Unit) = push {
        list(title) {
            note?.let(::note)
            options.forEach { (value, label) ->
                val on = value == current
                item(label, if (on) "正在使用" else null, if (on) R.drawable.ic_check else 0, if (on) RoundList.Style.ACCENT else RoundList.Style.PLAIN) {
                    // 选了原来的就什么都不改
                    onPick(value)
                    back()
                }
            }
        }
    }

    internal fun closePrivate() {
        clearLayers()
        closePage()
        showHome()
        toast("无痕标签页已关闭")
    }

    /** 把网址交给腕上AI，没装或者版本太旧时返回 null */
    private fun askAi(url: String, title: String): Intent? = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage("com.wristai")
        .putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, url)
        .takeIf { Address.isPublic(url) && it.resolveActivity(packageManager) != null }

    private fun saveOffline() {
        val page = page ?: return
        if (capturing) return toast("正在保存，稍等一下")
        val url = address
        val title = pageTitle.ifBlank { Address.host(url) }
        val app = applicationContext
        toast("正在保存，先不要离开这个网页")
        capturing = true
        page.snapshot { html ->
            capturing = false
            if (html == null) return@snapshot toast("没有保存成功，等网页加载完再试")
            disk.execute {
                val error = runCatching { offline.save(title, url, html) }.exceptionOrNull()
                // 这时可能已经离开浏览器了，也要说一声
                val text = if (error == null) "已保存，在首页的「离线网页」里看" else "离线网页存不下来：${error.message}"
                main.post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun find(text: String) {
        val page = page ?: return
        val frame = frame ?: return
        clearLayers()
        finding = true
        fun search(flags: Int) = page.session.finder.find(text, flags).accept { result ->
            if (result != null) frame.title.text = if (result.found) "${result.current}/${result.total}" else "没有找到"
        }
        page.session.finder.displayFlags = GeckoSession.FINDER_DISPLAY_HIGHLIGHT_ALL
        frame.setButtons(
            WebFrame.BarButton("↑", Colors.SURFACE, Color.WHITE, "上一处") { search(GeckoSession.FINDER_FIND_BACKWARDS) },
            WebFrame.BarButton("完成", Colors.accent, Colors.onAccent, "结束查找") { endFind() },
            WebFrame.BarButton("↓", Colors.SURFACE, Color.WHITE, "下一处") { search(0) },
        )
        search(0)
    }

    private fun endFind() {
        page?.session?.finder?.clear()
        frame?.let(::pageButtons)
        showTitle()
    }

    private fun linkMenu(link: String?, image: String?) {
        (page?.session?.selectionActionDelegate as? Selecting)?.clearSelection()
        push { linkPage(link, image) }
    }

    private fun linkPage(link: String?, image: String?) =
        list(if (link != null) "链接" else "图片") {
            if (link != null && Address.isWeb(link)) {
                note(link.take(120))
                // 无痕网页里的链接留在无痕里
                if (tab?.private == true) item("打开链接", icon = R.drawable.ic_private) { clearLayers(); page?.navigate(link) }
                else {
                    item("在新标签页打开", icon = R.drawable.ic_tab) { openInTab(link) }
                    item("无痕打开", icon = R.drawable.ic_private) { openPrivate(link) }
                }
                item("收藏链接", icon = R.drawable.ic_star) {
                    if (!library.isFavorite(link)) library.toggleFavorite(Bookmark(link, Address.host(link)))
                    clearLayers()
                    toast("已收藏")
                }
                item("复制链接", icon = R.drawable.ic_content_copy) { copy(link) }
            }
            if (image != null && Address.isWeb(image)) item("保存图片", icon = R.drawable.ic_image) {
                clearLayers()
                Engine.fetch(this@BrowserActivity, image, address).accept(
                    { if (it != null) download(it) },
                    { toast("图片下载失败") },
                )
            }
        }

    /** 网页可以自己发起下载，要先问用户 */
    private fun askDownload(response: WebResponse) {
        val length = Downloads.length(response)
        val name = Downloads.fileName(response.uri, response.headers)
        var accepted = false
        val close = { if (!accepted) response.body?.close() }
        confirm("下载这个文件？", name + if (length > 0) "\n${Downloads.size(length)}" else "", "下载", onClosed = close) {
            accepted = true
            download(response)
        }
    }

    private fun download(response: WebResponse) {
        toast("开始下载，可以离开浏览器。在首页的「下载内容」里看进度")
        // 不允许通知也照样下载，只是看不到进度
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(NOTIFY) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(NOTIFY), 1)
        val app = applicationContext
        Downloads.start(this, response) { name, error ->
            val text = if (error == null) "已下载：$name" else "$name 下载失败：$error"
            if (Plugins.host === this) toast(text) else DownloadService.announce(app, text)
        }
    }

    // ---- 插件 ----

    override fun confirm(plugin: WebExtension, permissions: List<String>, answer: (Boolean) -> Unit) {
        val all = permissions.any { it == "<all_urls>" || it.startsWith("*://*/") || it.startsWith("http://*/") || it.startsWith("https://*/") }
        val detail = if (all) "它能读取和修改你打开的所有网页，包括登录后的内容" else "需要的权限：" + permissions.joinToString("、").ifEmpty { "无" }
        var answered = false
        confirm("允许插件「${plugin.metaData.name}」？", detail, "允许", onClosed = { if (!answered) answer(false) }) {
            answered = true
            answer(true)
        }
    }

    override fun openTab(url: String?) {
        if (url != null) root.post { if (!isDestroyed) openInTab(url) }
    }

    override fun openPopup(plugin: WebExtension): GeckoSession {
        val session = GeckoSession()
        session.promptDelegate = Prompts(this, results)
        session.open(Engine.start(this))
        val view = GeckoView(this).apply {
            coverUntilFirstPaint(Color.BLACK)
            setSession(session)
        }
        val side = (resources.displayMetrics.widthPixels * (1 - Engine.VIEW_WIDTH) / 2).toInt()
        val bar = (resources.displayMetrics.heightPixels * 0.13f).toInt()
        val column = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            addView(view, FrameLayout.LayoutParams(-1, -1).apply { setMargins(side, bar, side, bar) })
            val close = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                addView(pill("关闭", Colors.accent, Colors.onAccent) { back() })
            }
            addView(close, FrameLayout.LayoutParams(-1, bar, Gravity.BOTTOM))
        }
        column.onRemoved { session.close() }
        push { column }
        return session
    }

    // ---- 一层层的页面 ----

    private val atHome get() = layers.firstOrNull()?.home == true

    /** 一个可以右滑返回的列表页 */
    internal fun list(title: String, fill: RoundList.() -> Unit) = RoundList(this, ::back).apply {
        title(title)
        fill()
    }

    internal fun push(build: () -> View) = add(Layer(build, build()))

    private fun add(layer: Layer) {
        layers.lastOrNull()?.view?.visibility = View.GONE
        layers += layer
        root.addView(layer.view, root.indexOfChild(clock))
        clock.visibility = View.VISIBLE
        setCovered(true)
        layer.view.requestFocus()
    }

    /** 重新生成最上面一页的内容，留在原来的位置 */
    internal fun refresh() {
        val layer = layers.lastOrNull() ?: return
        val old = layer.view
        val new = layer.build()
        if (new === old) return
        val from = (old as? Pager)?.current ?: old
        val to = (new as? Pager)?.current ?: new
        if (from is RoundList && to is RoundList) to.startAt = from.position
        val at = root.indexOfChild(old)
        root.removeView(old)
        root.addView(new, at)
        layer.view = new
    }

    internal fun back() {
        val layer = layers.removeLastOrNull() ?: return
        root.removeView(layer.view)
        hideKeyboard()
        val below = layers.lastOrNull()
        if (below == null) {
            val tab = tab
            when {
                page == null -> showHome()
                stale && tab != null -> show(tab)
                else -> {
                    clock.visibility = View.GONE
                    setCovered(false)
                }
            }
        } else {
            below.view.visibility = View.VISIBLE
            refresh()
        }
    }

    /** 关掉这一页，它上面可能还盖着别的 */
    private fun remove(view: View) {
        if (layers.lastOrNull()?.view === view) return back()
        layers.removeAll { it.view === view }
        root.removeView(view)
    }

    private fun View.onRemoved(block: () -> Unit) = addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = block()
    })

    private fun clearLayers() {
        layers.forEach { root.removeView(it.view) }
        layers.clear()
        hideKeyboard()
        clock.visibility = View.GONE
        setCovered(false)
    }

    private fun showHome() {
        remember()
        clearLayers()
        // 离线网页和图片看完就关掉
        if (tab == null) closePage()
        val build = { Pager(this, homePages(), homeIndex, { homeIndex = it }, ::finish) }
        add(Layer(build, build(), home = true))
        remindUpdate()
    }

    /** 换到首页的另一页，在首页时才用 */
    internal fun turnTo(index: Int) {
        homeIndex = index
        refresh()
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    /** 询问后执行 [onConfirm]，关掉这一页，再执行 [then]。[onClosed] 在这一页关掉时调用，不管选了哪个 */
    internal fun confirm(title: String, detail: String?, action: String, onClosed: () -> Unit = {}, then: () -> Unit = {}, onConfirm: () -> Unit) {
        val view = list(title) {
            if (!detail.isNullOrBlank()) note(detail)
            item(action, style = RoundList.Style.ACCENT) {
                onConfirm()
                back()
                then()
            }
            item("取消") { back() }
        }
        view.onRemoved(onClosed)
        push { view }
    }

    internal fun askAddress(initial: String, newTab: Boolean, private: Boolean = false) {
        val favorites = library.favorites
        val history = library.history
        fun go(url: String) {
            val page = page
            if (private || !newTab && tab?.private == true && page?.closed != false) return openPrivate(url)
            // 网页没开起来过的话，换网址也要重新开
            if (newTab || page == null || page.closed || !page.session.isOpen) return openInTab(url)
            clearLayers()
            address = url
            page.navigate(url)
        }
        ask(
            InputPage(
                this, if (private) "无痕搜索或输入网址" else "搜索或输入网址", initial, "打开", address = true, onVoice = ::listen, onCancel = ::back,
                suggest = { text ->
                    Address.suggest(text, favorites, history).forEach { page ->
                        val icon = if (page in favorites) R.drawable.ic_star else R.drawable.ic_history
                        item(page.title, Address.host(page.url), icon) { go(page.url) }
                    }
                },
            ) { go(Address.of(it, library.engine)) },
        )
    }

    private fun askText(title: String, initial: String, action: String, onDone: (String) -> Unit) =
        ask(InputPage(this, title, initial, action, onVoice = ::listen, onCancel = ::back, onDone = onDone))

    private fun listen(input: InputPage) {
        val voice = Voice.find(this) ?: return toast("要先装上腕上AI 0.7 以上，在它的「设置 → 语音」里选好识别服务")
        if (!results.start(voice) { input.insert(Voice.text(it)) }) toast("语音输入打不开")
    }

    private fun ask(page: InputPage) = push { page }

    // ---- 返回和表冠 ----

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val page = page
        when {
            !ready || layers.size == 1 && atHome -> finish()
            (layers.lastOrNull()?.view as? InputPage)?.closeKeyboard() == true -> Unit
            layers.isNotEmpty() -> back()
            page == null -> showHome()
            finding -> endFind()
            page.fullScreen -> page.session.exitFullScreen()
            canGoBack -> page.session.goBack()
            else -> showHome()
        }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent) =
        Crown.scroll(this, event)?.let(::scroll) ?: super.dispatchGenericMotionEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent) =
        Crown.scroll(this, event)?.let(::scroll) ?: super.dispatchKeyEvent(event)

    private fun scroll(px: Float): Boolean {
        val page = page
        val top = layers.lastOrNull()?.view
        when (val view = (top as? Pager)?.current ?: top) {
            is Scrollable -> view.scrollBy(Crown.whole(px))
            null -> if (page != null) frame?.scrollPage(page.session, px)
        }
        return true
    }

    private companion object {
        /** 写文件都在这里依次进行，不卡界面 */
        val disk: ExecutorService = Executors.newSingleThreadExecutor()
        const val TAB = "tab"
        const val PENDING = "pending"
        const val NOTIFY = "android.permission.POST_NOTIFICATIONS"
        const val APK = "application/vnd.android.package-archive"
        val FONTS = listOf(1f to "标准", 1.25f to "大", 1.5f to "特大", 0.85f to "小")
    }
}
