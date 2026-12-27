package com.wristweb

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.wristweb.kernel.Engine
import com.wristweb.kernel.Page
import com.wristweb.kernel.PageSource
import com.wristweb.kernel.Profile
import com.wristweb.kernel.ViewOptions
import com.wristweb.kernel.main
import org.json.JSONTokener
import java.util.UUID

/** 一个应用提交的网页，以及答复它的办法 */
internal class PageRequest(
    val client: Client,
    /** 编号由各应用自己定，不同应用会重复 */
    val id: Int,
    val source: PageSource,
    val js: String?,
    val delay: Long,
    val maxWait: Long,
    val sourceRegex: Regex?,
    val overrideRegex: Regex?,
    val title: String,
    /** 点「完成」时要不要网页源码 */
    val needBody: Boolean,
    /** 弹窗，不占满屏幕 */
    val sheet: Boolean,
    private val replyTo: Messenger,
) {
    /** 打开 [PageActivity] 时凭它找到这个请求 */
    val token = UUID.randomUUID().toString()

    private var answered = false
    private var death: IBinder.DeathRecipient? = null

    /** 对方的进程没了就执行 [block]，否则它的网页会一直占着位置 */
    fun whenClientDies(block: () -> Unit) {
        val recipient = IBinder.DeathRecipient { main.post(block) }
        death = recipient
        runCatching { replyTo.binder.linkToDeath(recipient, 0) }.onFailure { main.post(block) }
    }

    fun send(what: Int, fill: Bundle.() -> Unit) {
        post(replyTo, id, what, fill)
    }

    private fun answer(fill: Bundle.() -> Unit) {
        if (answered) return
        answered = true
        death?.let { runCatching { replyTo.binder.unlinkToDeath(it, 0) } }
        send(Protocol.RESULT, fill)
    }

    fun succeed(url: String, body: String, cookies: String?, redirected: Boolean) = answer {
        putString(Protocol.URL, url)
        putText(Protocol.BODY, body)
        putString(Protocol.COOKIES, cookies)
        putBoolean(Protocol.REDIRECTED, redirected)
    }

    fun fail(reason: String) = answer { putString(Protocol.ERROR, reason) }

    companion object {
        fun post(replyTo: Messenger, id: Int, what: Int, fill: Bundle.() -> Unit) {
            val message = Message.obtain(null, what)
            val data = Bundle().apply {
                putInt(Protocol.ID, id)
                fill()
            }
            message.data = data
            // 对方已经退出就不用答复了
            runCatching { replyTo.send(message) }
            data.closeTexts()
        }

        /** 不把规则写进原因：里面可能有账号。写错的规则只影响这一个请求 */
        private fun Bundle.rule(key: String, name: String) = getString(key)?.let { text ->
            runCatching { text.toRegex() }.getOrElse { throw IllegalArgumentException("书源的${name}规则写错了") }
        }

        /** 内容不对时抛出 [IllegalArgumentException] */
        fun from(client: Client, what: Int, data: Bundle, replyTo: Messenger): PageRequest {
            val headers = data.getBundle(Protocol.HEADERS)
            val profile = when {
                !client.guarded -> Profile.SCRIPTED
                what == Protocol.OPEN -> Profile.GUARDED_VIEW
                else -> Profile.GUARDED_RENDER
            }
            return PageRequest(
                client = client,
                id = data.getInt(Protocol.ID),
                source = PageSource(
                    profile = profile,
                    url = data.getString(Protocol.URL).orEmpty(),
                    html = data.takeText(Protocol.HTML),
                    headers = headers?.keySet().orEmpty().associateWith { headers!!.getString(it).orEmpty() },
                    userAgent = data.getString(Protocol.USER_AGENT),
                    cookies = data.getString(Protocol.COOKIES),
                    cookieDomain = data.getString(Protocol.COOKIE_DOMAIN),
                    clearCookies = data.getStringArrayList(Protocol.CLEAR_COOKIES).orEmpty(),
                    options = ViewOptions(javascript = data.getBoolean(Protocol.SCRIPTS, true)),
                ),
                js = data.takeText(Protocol.JS),
                delay = data.getLong(Protocol.DELAY),
                maxWait = data.getLong(Protocol.MAX_WAIT),
                sourceRegex = data.rule(Protocol.SOURCE_REGEX, "嗅探"),
                overrideRegex = data.rule(Protocol.OVERRIDE_REGEX, "跳转"),
                title = data.getString(Protocol.TITLE).orEmpty(),
                needBody = data.getBoolean(Protocol.NEED_BODY, true),
                sheet = data.getBoolean(Protocol.SHEET),
                replyTo = replyTo,
            )
        }
    }
}

/** 给别的应用用的网页内核。后台渲染一次只开一个，其余排队：手表内存放不下几个网页 */
class WebService : Service() {

    private val queue = ArrayDeque<PageRequest>()
    private var current: RenderJob? = null

    private val messenger = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            // 谁都能绑定这个服务，所以每条消息都先核对是谁发的，再去读内容
            val client = Client.of(this, message.sendingUid)
            if (client == null) Log.w(TAG, "拒绝 uid ${message.sendingUid} 的请求") else handle(client, message)
            true
        },
    )

    private fun handle(client: Client, message: Message) {
        if (message.what == Protocol.CANCEL) return cancel(client, message.data.getInt(Protocol.ID))
        if (message.what != Protocol.RENDER && message.what != Protocol.OPEN) return
        val replyTo = message.replyTo ?: return
        val request = try {
            PageRequest.from(client, message.what, message.data, replyTo)
        } catch (e: IllegalArgumentException) {
            return PageRequest.post(replyTo, message.data.getInt(Protocol.ID), Protocol.RESULT) { putString(Protocol.ERROR, e.message) }
        }
        // 应用自己做的网页没有网址，只有显示给用户看时可以这样
        val made = message.what == Protocol.OPEN && request.source.url.isEmpty() && request.source.html != null
        if (client.guarded && !made && !request.source.url.startsWith("http", true)) return request.fail("网址无效")
        request.whenClientDies { cancel(client, request.id) }
        if (message.what == Protocol.RENDER) {
            queue += request
            next()
        } else {
            opening += request
            Engine.start(this)
            // 页面不对外导出，只能用这个一次性的 PendingIntent 打开
            val intent = Intent(this, if (request.sheet) SheetActivity::class.java else PageActivity::class.java).putExtra(Protocol.TOKEN, request.token)
            val flags = PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            val page = PendingIntent.getActivity(this, ++opened, intent, flags)
            request.send(Protocol.READY) { putParcelable(Protocol.PAGE, page) }
        }
    }

    private fun cancel(client: Client, id: Int) {
        fun mine(request: PageRequest) = request.client == client && request.id == id
        queue.removeAll(::mine)
        opening.removeAll(::mine)
        PageActivity.close(::mine)
        current?.takeIf { mine(it.request) }?.finish()
    }

    private fun next() {
        if (current != null) return
        val request = queue.removeFirstOrNull() ?: return
        current = RenderJob(this, request) {
            current = null
            next()
        }.also { it.start() }
    }

    override fun onBind(intent: Intent): IBinder {
        Lifetime.hold(this)
        return messenger.binder
    }

    override fun onRebind(intent: Intent) = Lifetime.hold(this)

    override fun onUnbind(intent: Intent): Boolean {
        queue.clear()
        current?.finish()
        Lifetime.release(this, this)
        return true
    }

    companion object {
        private const val TAG = "WristWeb"
        private var opened = 0

        /** 已经提交、还没显示出来的网页 */
        internal val opening = mutableListOf<PageRequest>()
    }
}

/** 后台打开一个网页，等脚本给出结果 */
internal class RenderJob(service: WebService, val request: PageRequest, private val onFinish: () -> Unit) {

    private val page = Page(service, request.source, background = true)
    private var finished = false
    /** 结果有了，正在读 Cookie */
    private var succeeded = false
    private var retry = 0
    private var scriptError = ""
    private val sniffing = request.sourceRegex != null || request.overrideRegex != null
    private val evaluate = Runnable { evaluate() }

    fun start() {
        page.onError = {
            request.fail(it)
            finish()
        }
        page.onNavigate = { url ->
            (request.overrideRegex?.matches(url) == true).also { if (it) succeed(request.source.url, url) }
        }
        page.onStop = { evaluateAfter(100 + request.delay) }
        page.onCookiesCleared = { request.send(Protocol.COOKIES_CLEARED) {} }
        if (request.sourceRegex != null) {
            page.onRequest = { url -> if (!finished && request.sourceRegex.matches(url)) succeed(request.source.url, url) }
        }
        page.open()
        if (request.maxWait > 0) evaluateAfter(request.maxWait)
    }

    private fun evaluateAfter(delay: Long) {
        main.removeCallbacks(evaluate)
        main.postDelayed(evaluate, delay)
    }

    private fun evaluate() {
        if (finished) return
        if (sniffing) {
            // 只是触发网页去加载资源，结果从请求地址里等
            request.js?.takeIf { it.isNotEmpty() }?.let { js -> page.eval(js) {} }
            return
        }
        page.eval(request.js?.ifEmpty { null } ?: OUTER_HTML) { answer ->
            answer.error?.let { scriptError = "：$it" }
            if (finished) return@eval
            val text = decode(answer.json)
            when {
                !text.isNullOrEmpty() -> succeed(page.url, text)
                // 后面还有别的网页在排队，写错的脚本不用反复试
                answer.broken || retry++ > 30 -> {
                    request.fail("网页脚本没有给出结果$scriptError")
                    finish()
                }
                else -> evaluateAfter(minOf(retry * 200L, 1000L))
            }
        }
    }

    private fun succeed(url: String, body: String) {
        if (finished || succeeded) return
        succeeded = true
        page.cookies { cookies ->
            request.succeed(url, body, cookies, page.redirected)
            finish()
        }
    }

    fun finish() {
        if (finished) return
        finished = true
        main.removeCallbacks(evaluate)
        page.close()
        onFinish()
    }

    companion object {
        const val OUTER_HTML = "document.documentElement.outerHTML"

        /** 字符串去掉引号和转义，其他类型保持 JSON 原样，null 表示还没有结果 */
        fun decode(json: String): String? {
            if (json == "null") return null
            if (!json.startsWith("\"")) return json
            return JSONTokener(json).nextValue() as? String
        }
    }
}
