package com.wristweb.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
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
import com.wristweb.Colors
import com.wristweb.Crown
import com.wristweb.Lifetime
import com.wristweb.Prompts
import com.wristweb.WebFrame
import com.wristweb.dp
import com.wristweb.kernel.Engine
import com.wristweb.kernel.Page
import com.wristweb.kernel.PageSource
import com.wristweb.kernel.Profile
import com.wristweb.pill

/**
 * 简单的浏览器：首页（输入、收藏、历史）、网页、菜单。
 * 对外只接受 http/https 网址，不返回任何结果。
 */
class BrowserActivity : Activity() {

    private lateinit var library: Library
    private lateinit var root: FrameLayout

    /** 盖在网页上面的一层：首页、菜单或输入框，没有则为 null */
    private var panel: View? = null
    private var frame: WebFrame? = null
    private var page: Page? = null

    private var address = ""
    private var pageTitle = ""
    private var loading = false
    private var progress = 0
    private var canGoBack = false
    private var canGoForward = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        library = Library(this)
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        val url = if (savedInstanceState != null) savedInstanceState.getString(ADDRESS) else intent.webAddress()
        if (url.isNullOrEmpty()) showHome() else open(url)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.webAddress()?.let(::open)
    }

    private fun Intent.webAddress() = dataString?.takeIf { action == Intent.ACTION_VIEW && Address.isWeb(it) }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ADDRESS, address)
    }

    override fun onStart() {
        super.onStart()
        Lifetime.hold(this)
        Engine.setFontScale(library.fontScale)
    }

    override fun onStop() {
        super.onStop()
        // 字号对所有网页生效，不看浏览器时还原，不影响别的应用读网页
        Engine.setFontScale(1f)
        // 放到后台一阵子就退出，再打开时按保存的网址恢复
        Lifetime.release(this, this, delay = if (isFinishing) 15_000 else 180_000)
    }

    override fun onDestroy() {
        page?.close()
        super.onDestroy()
    }

    // ---- 网页 ----

    private fun open(url: String) {
        closePanel()
        address = url
        page?.takeUnless { it.closed }?.let { return it.navigate(url) }

        val frame = WebFrame(this)
        val page = Page(this, PageSource(Profile.BROWSER, url), background = false)
        this.frame = frame
        this.page = page
        pageTitle = ""
        canGoBack = false
        canGoForward = false
        frame.title.setOnClickListener { showInput(address) }
        frame.buttons.addView(pill("返回", Colors.SURFACE, Color.WHITE) { onBackPressed() })
        frame.buttons.addView(pill("菜单", Colors.ACCENT, Color.BLACK) { showMenu() })
        root.removeAllViews()
        root.addView(frame)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        page.onLoading = { on ->
            loading = on
            progress = 0
            if (on) {
                failed = false
                pageTitle = ""
                frame.showMessage(null)
            } else {
                address = page.url
                // 网页没有标题时也记一条
                record()
            }
            showTitle()
        }
        page.onProgress = {
            progress = it
            showTitle()
        }
        page.onTitle = {
            address = page.url
            pageTitle = it
            showTitle()
            if (!loading) record()
        }
        page.onBackState = { canGoBack = it }
        page.onForwardState = { canGoForward = it }
        page.onFullScreen = frame::setFullScreen
        page.onError = { reason ->
            loading = false
            failed = true
            // 内核崩溃或内存不够时窗口已经关了，刷新时重新开一个
            if (!page.session.isOpen) page.close()
            showTitle()
            frame.showMessage("$reason\n\n可以在菜单里刷新重试")
        }
        page.session.promptDelegate = Prompts(this)
        page.open()
        Engine.setFontScale(library.fontScale)
        Engine.whenInstalled { if (!page.closed) frame.web.setSession(page.session) }
        showTitle()
    }

    /** 这次加载出错了，不记进历史 */
    private var failed = false

    private fun record() {
        if (!failed && Address.isWeb(address)) library.visit(Bookmark(address, pageTitle.ifBlank { Address.host(address) }))
    }

    private fun showTitle() {
        val name = pageTitle.ifBlank { Address.host(address) }
        frame?.title?.text = if (loading) "$progress%\n$name" else name
    }

    private fun reload() {
        frame?.showMessage(null)
        open(address)
    }

    private fun closePage() {
        page?.close()
        page = null
        frame = null
        address = ""
        root.removeAllViews()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---- 首页、菜单、输入 ----

    private fun show(view: View) {
        closePanel()
        panel = view
        root.addView(view)
        view.requestFocus()
    }

    private fun closePanel() {
        val view = panel ?: return
        panel = null
        root.removeView(view)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun showHome() {
        closePage()
        val home = ListPanel(this) { onBackPressed() }
        home.title("腕上浏览器")
        home.item("搜索或输入网址", accent = true) { showInput("") }
        val favorites = library.favorites
        if (favorites.isNotEmpty()) home.section("收藏")
        favorites.forEach { home.item(it.title, Address.host(it.url)) { open(it.url) } }
        val history = library.history
        if (history.isNotEmpty()) home.section("历史")
        history.forEach { home.item(it.title, Address.host(it.url)) { open(it.url) } }
        home.section("其他")
        home.item("字号", fontLabel()) { nextFont(); showHome() }
        home.item("清除浏览数据", "历史、登录状态和缓存，保留收藏") { confirmClear() }
        show(home)
    }

    private fun confirmClear() {
        val panel = ListPanel(this) { showHome() }
        panel.title("清除浏览数据？")
        panel.item("清除", "网站都会退出登录", accent = true) {
            library.clearHistory()
            Engine.clearData(this, Profile.BROWSER)
            showHome()
        }
        panel.item("取消") { showHome() }
        show(panel)
    }

    private fun showMenu() {
        val page = page ?: return
        val menu = ListPanel(this, ::closePanel)
        menu.title(Address.host(address))
        if (loading) menu.item("停止加载") { closePanel(); page.session.stop() }
        else menu.item("刷新") { closePanel(); reload() }
        if (canGoForward) menu.item("前进") { closePanel(); page.session.goForward() }
        menu.item(if (library.isFavorite(address)) "取消收藏" else "收藏") {
            library.toggleFavorite(Bookmark(address, pageTitle.ifBlank { Address.host(address) }))
            closePanel()
        }
        menu.item("搜索或输入网址") { showInput(address) }
        menu.item("字号", fontLabel()) { nextFont(); showMenu() }
        menu.item("回到首页") { showHome() }
        show(menu)
    }

    private fun fontLabel() = FONTS.minBy { kotlin.math.abs(it.first - library.fontScale) }.second

    private fun nextFont() {
        val next = FONTS.indexOfFirst { it.second == fontLabel() } + 1
        library.fontScale = FONTS[next % FONTS.size].first
        Engine.setFontScale(library.fontScale)
    }

    private fun showInput(initial: String) {
        val input = EditText(this).apply {
            setText(initial)
            hint = "搜索或输入网址"
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(Colors.DIM)
            gravity = Gravity.CENTER
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
        }
        fun submit() {
            if (input.text.isNotBlank()) open(Address.of(input.text.toString()))
        }
        input.setOnEditorActionListener { _, action, event ->
            // 有的输入法发「前往」，有的发回车键（按下和松开各一次）
            val go = action == EditorInfo.IME_ACTION_GO || event?.action == KeyEvent.ACTION_DOWN
            if (go) submit()
            go
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(dp(24), 0, dp(24), 0)
            isClickable = true
        }
        column.addView(input, LinearLayout.LayoutParams(-1, -2))
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        buttons.addView(pill("取消", Colors.SURFACE, Color.WHITE) { onBackPressed() })
        buttons.addView(pill("打开", Colors.ACCENT, Color.BLACK) { submit() })
        column.addView(buttons)
        show(column)
        input.requestFocus()
        input.post { getSystemService(InputMethodManager::class.java).showSoftInput(input, 0) }
    }

    // ---- 返回和表冠 ----

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val page = page
        when {
            // 首页上的输入框退回首页；首页本身退出应用
            page == null -> if (panel is ListPanel) finish() else showHome()
            panel != null -> closePanel()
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
        when (val panel = panel) {
            is ListPanel -> panel.scrollBy(0, px.toInt())
            null -> if (page != null) frame?.scrollPage(page.session, px)
        }
        return true
    }

    private companion object {
        const val ADDRESS = "address"
        val FONTS = listOf(1f to "标准", 1.25f to "大", 1.5f to "特大", 0.85f to "小")
    }
}
