package com.wristweb

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.wristweb.kernel.Engine
import com.wristweb.kernel.Page

/** 替别的应用显示网页。点「完成」把当前网页的源码和 Cookie 交回去 */
open class PageActivity : Activity() {

    protected open val sheet = false

    private var page: Page? = null
    private var request: PageRequest? = null
    private var canGoBack = false
    private lateinit var frame: WebFrame
    private lateinit var root: FrameLayout
    private var pageTitle = ""
    private var menu: RoundList? = null
    private var font = 0
    private val results = Results(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra(Protocol.TOKEN)
        val request = WebService.opening.find { it.token == token }
        if (request == null) {
            // 进程被系统回收过，原来的请求已经没了
            finish()
            return
        }
        WebService.opening.remove(request)
        this.request = request
        shown += this
        Lifetime.hold(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        Colors.load(this)
        Crown.load(this)
        root = FrameLayout(this)
        frame = WebFrame(this, sheet)
        frame.title.setOnClickListener { showMenu() }
        root.addView(frame)
        onFrame(root, frame)
        setContentView(root)
        pageTitle = request.title
        showTitle()
        open(request)
    }

    /** 摆好网页画面。弹窗在这里留出上面的空，并接管拖动 */
    internal open fun onFrame(root: FrameLayout, frame: WebFrame) = Unit

    internal open fun onFullScreen(on: Boolean) = frame.setFullScreen(on)

    private fun open(request: PageRequest) {
        page?.close()
        canGoBack = false
        showButtons()
        val page = Page(this, request.source, background = false)
        this.page = page
        page.onCookiesCleared = { request.send(Protocol.COOKIES_CLEARED) {} }
        page.onTitle = {
            if (it.isNotBlank()) pageTitle = it
            showTitle()
        }
        page.onLoading = {
            if (it) frame.onPageStarted()
            frame.setProgress(if (it) 0 else null)
        }
        page.onProgress = frame::setProgress
        page.onShown = frame::onPageShown
        page.onError = { frame.showError(it, "重试" to ::retry, "关闭" to ::finish) }
        page.onFullScreen = ::onFullScreen
        page.onBackState = {
            canGoBack = it
            showButtons()
        }
        page.session.promptDelegate = Prompts(this, results)
        page.open()
        Engine.whenInstalled { if (!page.closed) frame.web.setSession(page.session) }
    }

    private fun showTitle() {
        // 小箭头提示标题能点
        frame.title.text = if (completing) "正在返回…" else "$pageTitle ▾"
    }

    private fun showButtons() = frame.setButtons(
        WebFrame.BarButton(if (canGoBack) "返回" else "关闭", Colors.SURFACE, Color.WHITE) { onBackPressed() },
        if (sheet) WebFrame.BarButton("更多", Colors.SURFACE, Color.WHITE, onClick = ::showMenu)
        else WebFrame.BarButton("完成", Colors.accent, Colors.onAccent, onClick = ::complete),
    )

    /** 还没开始加载、窗口已经没了的要重新开一个；其余刷新就行，登录到一半的状态还在 */
    private fun retry() {
        val page = page
        if (page != null && page.loaded && page.session.isOpen) page.session.reload() else request?.let(::open)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) = results.deliver(requestCode, resultCode, data)

    /** 登录、填表时常要用的几样，不用离开这一页 */
    private fun showMenu() = openMenu("网页") {
        item("重新加载", icon = R.drawable.ic_refresh) { closeMenu(); retry() }
        item("网页范围", if (frame.fits) "完整显示四个角" else "宽一点", R.drawable.ic_fit_screen) {
            choose("网页范围", listOf(false to "宽一点", true to "完整显示四个角"), frame.fits) { frame.fits = it }
        }
        item("网页字号", FONTS[font].second, R.drawable.ic_format_size) {
            choose("网页字号", FONTS.mapIndexed { i, (_, label) -> i to label }, font) {
                font = it
                Engine.setFontScale(FONTS[it].first)
            }
        }
        item("回到网页", icon = R.drawable.ic_close, onClick = ::closeMenu)
    }

    private fun openMenu(title: String, fill: RoundList.() -> Unit) {
        closeMenu()
        menu = RoundList(this, ::closeMenu).apply {
            title(title)
            fill()
        }.also(root::addView)
    }

    private fun <T> choose(title: String, options: List<Pair<T, String>>, current: T, onPick: (T) -> Unit) = openMenu(title) {
        options.forEach { (value, label) ->
            item(label, style = if (value == current) RoundList.Style.ACCENT else RoundList.Style.PLAIN) {
                onPick(value)
                closeMenu()
            }
        }
    }

    private fun closeMenu() {
        menu?.let(root::removeView)
        menu = null
    }

    private var completing = false

    private fun complete() {
        val page = page ?: return finish()
        val request = request ?: return finish()
        if (completing) return
        completing = true
        showTitle()
        fun answer(body: String) = page.cookies { cookies ->
            request.succeed(page.url, body, cookies, page.redirected)
            finish()
        }
        if (!request.needBody) return answer("")
        page.eval(RenderJob.OUTER_HTML, timeout = 10_000) {
            val body = RenderJob.decode(it.json)
            if (body != null) return@eval answer(body)
            completing = false
            showTitle()
            Toast.makeText(this, "没有读到网页内容，等加载完再点一次「完成」", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val page = page ?: return finish()
        when {
            menu != null -> closeMenu()
            page.fullScreen -> page.session.exitFullScreen()
            canGoBack -> page.session.goBack()
            else -> finish()
        }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent) =
        Crown.scroll(this, event)?.let(::scrollPage) ?: super.dispatchGenericMotionEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent) =
        Crown.scroll(this, event)?.let(::scrollPage) ?: super.dispatchKeyEvent(event)

    private fun scrollPage(px: Float): Boolean {
        val menu = menu
        if (menu != null) menu.scrollBy(Crown.whole(px)) else page?.let { frame.scrollPage(it.session, px) }
        return true
    }

    override fun onDestroy() {
        // 没点完成就离开，也要答复，不然对方会一直等
        request?.fail(CANCELLED)
        page?.close()
        // 字号对所有网页生效，不影响后面打开的
        if (font != 0) Engine.setFontScale(1f)
        shown -= this
        Lifetime.release(this, this)
        super.onDestroy()
    }

    companion object {
        private const val CANCELLED = "cancelled"
        private val FONTS = listOf(1f to "标准", 1.25f to "大", 1.5f to "特大", 0.85f to "小")

        /** 两个应用可能各开着一个，销毁时移除 */
        private val shown = mutableSetOf<PageActivity>()

        internal fun close(which: (PageRequest) -> Boolean) = shown.filter { it.request?.let(which) == true }.forEach { it.finish() }
    }
}
