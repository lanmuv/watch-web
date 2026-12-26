package com.wristweb

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.wristweb.kernel.Engine
import com.wristweb.kernel.Page

/** 替别的应用显示网页。点「完成」把当前网页的源码和 Cookie 交回去 */
class PageActivity : Activity() {

    private var page: Page? = null
    private var request: PageRequest? = null
    private var canGoBack = false
    private lateinit var frame: WebFrame
    private lateinit var backButton: TextView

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
        frame = WebFrame(this)
        frame.title.text = request.title
        backButton = pill("关闭", Colors.SURFACE, Color.WHITE) { onBackPressed() }
        frame.buttons.addView(backButton)
        frame.buttons.addView(pill("完成", Colors.accent, Colors.onAccent) { complete() })
        setContentView(frame)

        val page = Page(this, request.source, background = false)
        this.page = page
        page.onCookiesCleared = { request.send(Protocol.COOKIES_CLEARED) {} }
        page.onTitle = { if (it.isNotBlank()) frame.title.text = it }
        page.onLoading = { if (it) frame.onPageStarted() }
        page.onShown = frame::onPageShown
        page.onError = frame::showError
        page.onFullScreen = frame::setFullScreen
        page.onBackState = {
            canGoBack = it
            backButton.text = if (it) "返回" else "关闭"
        }
        page.session.promptDelegate = Prompts(this)
        page.open()
        Engine.whenInstalled { if (!page.closed) frame.web.setSession(page.session) }
    }

    private var completing = false

    private fun complete() {
        val page = page ?: return finish()
        val request = request ?: return finish()
        if (completing) return
        completing = true
        fun answer(body: String) = page.cookies { cookies ->
            request.succeed(page.url, body, cookies, page.redirected)
            finish()
        }
        if (!request.needBody) return answer("")
        page.eval(RenderJob.OUTER_HTML, timeout = 10_000) {
            val body = RenderJob.decode(it.json)
            if (body != null) return@eval answer(body)
            completing = false
            Toast.makeText(this, "没有读到网页内容，等加载完再点一次「完成」", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val page = page ?: return finish()
        when {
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
        page?.let { frame.scrollPage(it.session, px) }
        return true
    }

    override fun onDestroy() {
        // 没点完成就离开，也要答复，不然对方会一直等
        request?.fail(CANCELLED)
        page?.close()
        shown -= this
        Lifetime.release(this, this)
        super.onDestroy()
    }

    companion object {
        private const val CANCELLED = "cancelled"

        /** 两个应用可能各开着一个，销毁时移除 */
        private val shown = mutableSetOf<PageActivity>()

        internal fun close(which: (PageRequest) -> Boolean) = shown.filter { it.request?.let(which) == true }.forEach { it.finish() }
    }
}
