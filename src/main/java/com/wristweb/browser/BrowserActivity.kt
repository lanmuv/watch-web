package com.wristweb.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.wristweb.Colors
import com.wristweb.Crown
import com.wristweb.Lifetime
import com.wristweb.Prompts
import com.wristweb.R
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Colors.load(this)
        library = Library(this)
        // 上一个界面的标签页可能还没写完
        disk.submit {}.get()
        tabs = Tabs(File(filesDir, "tabs.json"), disk) { main.post(::warnUnsaved) }
        offline = Offline(File(filesDir, "offline"))
        Downloads.cleanUp(this)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        clock = Clock(this)
        root.addView(clock, FrameLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.13f).toInt()))
        setContentView(root)
        showHome()
        val last = savedInstanceState?.getLong(TAB)?.let(tabs::find)
        when {
            last != null -> show(last)
            savedInstanceState == null -> intent.webAddress()?.let(::openInTab)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.webAddress()?.let(::openInTab)
    }

    private fun Intent.webAddress() = dataString?.takeIf { action == Intent.ACTION_VIEW && Address.isWeb(it) }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!atHome) tab?.let { outState.putLong(TAB, it.id) }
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

    // ---- 标签页 ----

    internal fun openInTab(url: String) = show(tabs.open(url))

    internal fun show(tab: Tab) {
        tabs.touch(tab)
        val alive = this.tab === tab && page?.closed == false && !stale
        clearLayers()
        if (alive) return setCovered(false)
        display(PageSource(Profile.BROWSER, tab.url, options = library.options, state = tab.state), tab)
    }

    internal fun closeTab(tab: Tab) {
        if (this.tab === tab) closePage()
        tabs.close(tab)
    }

    internal fun closeAllTabs() {
        closePage()
        tabs.clear()
    }

    internal fun openOffline(page: Offline.Saved) {
        val html = runCatching { page.file.readBytes() }.getOrNull() ?: return toast("这份离线网页读不出来了")
        open(Document(html, Page.HTML), page.title)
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
            (mime.startsWith("image/") || mime == "text/plain") && file.length() < 10 shl 20 ->
                open(Document(file.readBytes(), if (mime == "text/plain") "$mime;charset=utf-8" else mime), file.name)
            mime == APK -> if (!Downloads.install(this, file)) toast("允许安装后，再点一次文件")
            !Downloads.openWith(this, file) -> toast("手表上没有能打开这种文件的应用")
        }
    }

    /** 记下当前标签页的位置 */
    private fun remember() {
        val tab = tab
        val page = page
        if (tab != null && page != null) {
            tabs.update(
                tab,
                url = if (Address.isWeb(page.url)) page.url else tab.url,
                title = pageTitle.ifBlank { tab.title },
                state = page.state(),
            )
        }
        tabs.save()
    }

    private fun closePage() {
        remember()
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
            frame.showError("$reason\n\n可以在菜单里刷新重试")
        }
        page.session.promptDelegate = Prompts(this)
        page.open()
        applyLook()
        Engine.whenInstalled {
            if (page.closed) return@whenInstalled
            frame.web.setSession(page.session)
            Plugins.setCurrent(page.session, true)
        }
        showTitle()
    }

    private fun pageButtons(frame: WebFrame) {
        finding = false
        frame.buttons.removeAllViews()
        frame.buttons.addView(pill("返回", Colors.SURFACE, Color.WHITE) { onBackPressed() })
        frame.buttons.addView(pill("菜单", Colors.accent, Colors.onAccent) { push { pageMenu() } })
    }

    private fun record() {
        if (!failed && tab != null && Address.isWeb(address)) library.visit(Bookmark(address, pageTitle.ifBlank { Address.host(address) }))
    }

    private fun showTitle() {
        val name = pageTitle.ifBlank { Address.host(address) }
        frame?.title?.text = if (loading) "$progress%\n$name" else name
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
            if (canGoForward) item("前进", icon = R.drawable.ic_arrow_forward) { clearLayers(); page.session.goForward() }
            item(if (library.isFavorite(address)) "取消收藏" else "收藏", icon = R.drawable.ic_star) {
                library.toggleFavorite(Bookmark(address, pageTitle.ifBlank { Address.host(address) }))
                refresh()
            }
            item("搜索或输入网址", icon = R.drawable.ic_search) { askAddress(address, newTab = false) }
            item("标签页", "${tabs.all.size} 个", R.drawable.ic_tab) { homeIndex = 0; showHome() }
            item("页内查找", icon = R.drawable.ic_find_in_page) { askText("要找的文字", "", "查找", ::find) }
            item("保存离线网页", icon = R.drawable.ic_download_for_offline) { clearLayers(); saveOffline() }
            item("网页字号", fontLabel(), R.drawable.ic_format_size) { nextFont(); refresh() }
            item(if (desktop) "换回手机版网页" else "看电脑版网页", icon = R.drawable.ic_desktop_windows) {
                desktop = !desktop
                page.setDesktop(desktop)
                clearLayers()
                reload()
            }
            item("插件", icon = R.drawable.ic_extension) { openPlugins() }
            item("设置", icon = R.drawable.ic_settings) { push { settingsPage() } }
            item("回到首页", icon = R.drawable.ic_home) { homeIndex = 1; showHome() }
        }
    }

    private fun reload() {
        val page = page ?: return
        when {
            page.closed -> tab?.let(::show)
            failed -> page.navigate(address)
            else -> page.session.reload()
        }
    }

    internal fun fontLabel() = FONTS.minBy { kotlin.math.abs(it.first - library.fontScale) }.second

    internal fun nextFont() {
        val next = FONTS.indexOfFirst { it.second == fontLabel() } + 1
        library.fontScale = FONTS[next % FONTS.size].first
        applyLook()
    }

    private fun saveOffline() {
        val page = page ?: return
        val url = address
        val title = pageTitle.ifBlank { Address.host(url) }
        toast("正在保存…")
        page.snapshot { html ->
            if (html == null) return@snapshot toast("没有保存成功，等网页加载完再试")
            disk.execute {
                val error = runCatching { offline.save(title, url, html) }.exceptionOrNull()
                main.post {
                    if (!isDestroyed) toast(if (error == null) "已保存，在首页的「离线网页」里看" else "存不下来：${error.message}")
                }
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
        frame.buttons.removeAllViews()
        frame.buttons.addView(pill("↑", Colors.SURFACE, Color.WHITE) { search(GeckoSession.FINDER_FIND_BACKWARDS) })
        frame.buttons.addView(pill("↓", Colors.SURFACE, Color.WHITE) { search(0) })
        frame.buttons.addView(pill("完成", Colors.accent, Colors.onAccent) { endFind() })
        search(0)
    }

    private fun endFind() {
        page?.session?.finder?.clear()
        frame?.let(::pageButtons)
        showTitle()
    }

    private fun linkMenu(link: String?, image: String?) = push {
        list(if (link != null) "链接" else "图片") {
            if (link != null && Address.isWeb(link)) {
                note(link.take(120))
                item("在新标签页打开", icon = R.drawable.ic_tab) { openInTab(link) }
                item("收藏链接", icon = R.drawable.ic_star) {
                    if (!library.isFavorite(link)) library.toggleFavorite(Bookmark(link, Address.host(link)))
                    clearLayers()
                    toast("已收藏")
                }
            }
            if (image != null && Address.isWeb(image)) item("保存图片", icon = R.drawable.ic_image) {
                clearLayers()
                Engine.fetch(this@BrowserActivity, image, address).accept(
                    { if (it != null) download(it) },
                    { toast("图片下载失败") },
                )
            }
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
        toast("开始下载，在首页的「下载内容」里看进度")
        Downloads.start(this, response) { name, error -> toast(if (error == null) "已下载：$name" else "下载失败：$error") }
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
        session.promptDelegate = Prompts(this)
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
        column.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = session.close()
        })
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
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    /** 询问后执行。[onClosed] 在这一页关掉时调用，不管选了哪个 */
    internal fun confirm(title: String, detail: String?, action: String, onClosed: () -> Unit = {}, onConfirm: () -> Unit) {
        val view = list(title) {
            if (!detail.isNullOrBlank()) note(detail)
            item(action, style = RoundList.Style.ACCENT) {
                onConfirm()
                back()
            }
            item("取消") { back() }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) = onClosed()
        })
        push { view }
    }

    internal fun askAddress(initial: String, newTab: Boolean) = askText("搜索或输入网址", initial, "打开") { text ->
        val url = Address.of(text, library.engine)
        val page = page
        if (newTab || page == null || page.closed) return@askText openInTab(url)
        clearLayers()
        address = url
        page.navigate(url)
    }

    private fun askText(hint: String, initial: String, action: String, onDone: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            this.hint = hint
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(Colors.DIM)
            gravity = Gravity.CENTER
            maxLines = 3
            background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(Colors.SURFACE) }
            setPadding(dp(16), dp(12), dp(16), dp(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
        }
        fun submit() {
            if (input.text.isNotBlank()) onDone(input.text.toString())
        }
        input.setOnEditorActionListener { _, id, event ->
            // 有的输入法发「前往」，有的发回车键（按下和松开各一次）
            val go = id == EditorInfo.IME_ACTION_GO || event?.action == KeyEvent.ACTION_DOWN
            if (go) submit()
            go
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(20), 0, dp(20), 0)
            isClickable = true
        }
        column.addView(input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        buttons.addView(pill("取消", Colors.SURFACE, Color.WHITE) { back() })
        buttons.addView(pill(action, Colors.accent, Colors.onAccent) { submit() })
        column.addView(buttons)
        push { column }
        input.requestFocus()
        input.post { getSystemService(InputMethodManager::class.java).showSoftInput(input, 0) }
    }

    // ---- 返回和表冠 ----

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val page = page
        when {
            layers.size == 1 && atHome -> finish()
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
            is RoundList -> view.scrollBy(px.toInt())
            null -> if (page != null) frame?.scrollPage(page.session, px)
        }
        return true
    }

    private companion object {
        /** 写文件都在这里依次进行，不卡界面 */
        val disk: ExecutorService = Executors.newSingleThreadExecutor()
        const val TAB = "tab"
        const val APK = "application/vnd.android.package-archive"
        val FONTS = listOf(1f to "标准", 1.25f to "大", 1.5f to "特大", 0.85f to "小")
    }
}
