package com.wristweb.kernel

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.util.UUID

/** 网页用哪一份登录数据、受哪些限制。各份数据互相看不到 */
internal enum class Profile(val contextId: String?, val guarded: Boolean = false) {
    /** 给应用执行脚本：可以读写 Cookie、替换内容、嗅探请求。扩展的 Cookie 接口只认默认那份数据 */
    SCRIPTED(null),

    /** 桌面上的浏览器 */
    BROWSER("browser"),

    /**
     * 网址来自不可信的地方（例如 AI 给的）：用隐私模式打开，只能访问公网，关掉就清除。
     * 后台读取和用户自己看的分开，后台读取时不会带上用户刚登录的账号。
     */
    GUARDED_RENDER("render", guarded = true),
    GUARDED_VIEW("view", guarded = true),

    /** 浏览器的无痕标签页。和受限网页走同一条路，所以也只能访问公网，插件也管不到 */
    PRIVATE("private", guarded = true),
}

/** 要打开的网页。[cookies]、[cookieDomain]、[clearCookies] 只对 [Profile.SCRIPTED] 有效 */
internal class PageSource(
    val profile: Profile,
    val url: String,
    /** 用这份网页代替服务器返回的内容。受限的网页（[Profile.GUARDED_VIEW]）直接显示它，仍然只能访问公网 */
    val html: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val userAgent: String? = null,
    val cookies: String? = null,
    val cookieDomain: String? = null,
    /** 应用那边已经清掉登录的域名，打开之前这里也清掉 */
    val clearCookies: List<String> = emptyList(),
    /** 给应用执行脚本的网页只看其中的 javascript */
    val options: ViewOptions = ViewOptions(),
    /** 以下只对 [Profile.BROWSER] 有效 */
    /** 上次离开时的 [Page.state]，恢复前进后退记录和滚动位置 */
    val state: String? = null,
    /** 直接显示这份内容，不联网 */
    val document: Document? = null,
)

/** 浏览器设置里能改的选项 */
internal data class ViewOptions(val desktop: Boolean = false, val blockTrackers: Boolean = false, val javascript: Boolean = true)

internal class Document(val bytes: ByteArray, val mime: String)

/** 一个网页。加载完成、出错和跳转都通过回调告知 */
internal class Page(context: Context, private val source: PageSource, private val background: Boolean) : WebExtension.MessageDelegate, WebExtension.PortDelegate {

    var onStop: ((url: String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    /** 返回 true 表示拦下这次跳转 */
    var onNavigate: ((url: String) -> Boolean)? = null
    var onLoading: ((Boolean) -> Unit)? = null
    /** 网页在屏幕上画出来了。加载完以后还要过一会儿才有画面 */
    var onShown: (() -> Unit)? = null
    /** 0 到 100 */
    var onProgress: ((Int) -> Unit)? = null
    var onBackState: ((Boolean) -> Unit)? = null
    var onForwardState: ((Boolean) -> Unit)? = null
    var onFullScreen: ((Boolean) -> Unit)? = null
    var onTitle: ((String) -> Unit)? = null
    /** 长按了链接或图片，没有的那个是 null */
    var onLongPress: ((link: String?, image: String?) -> Unit)? = null
    /** 服务器给的不是网页。不下载也要关掉 body */
    var onDownload: ((WebResponse) -> Unit)? = null
    /** 网页发出的每个请求地址，打开前设置，只对 [Profile.SCRIPTED] 有效 */
    var onRequest: ((url: String) -> Unit)? = null
    /** 换上去的网页没有生效 */
    fun onReplaceFailed() = loadData(source.html.orEmpty())

    /** 应用要求清掉的 Cookie 已经清好 */
    var onCookiesCleared: (() -> Unit)? = null

    /** 扩展凭它把请求和换内容对应到这个网页 */
    private val token = UUID.randomUUID().toString()
    private val onRefused = { url: String -> if (url == navigating) onError?.invoke(blocked(source.profile)) }
    /** 正在前往的网址 */
    private var navigating = ""

    var url = source.url
        private set
    var redirected = false
        private set
    var closed = false
        private set
    var fullScreen = false
        private set

    private val runtime = Engine.start(context)
    private var started = false
    /** 内核启动完、真正开始加载之前可以换 */
    private var target = source.url
    private var state = source.state
    private var latest: GeckoSession.SessionState? = null
    /** 已经开始加载网页。启动内核时就失败的话一直是 false，这时刷新没有用，要重新开一个 */
    var loaded = false
        private set
    private var port: WebExtension.Port? = null
    private val pending = Replies<Evaluated>(timeout = 0)
    /** 应用给的 Cookie 全都写进去了 */
    private var cookiesComplete = true

    val session = GeckoSession(
        GeckoSessionSettings.Builder()
            // 空字符串也算指定了标识，电脑版网页就不起作用了
            .apply { if (!source.userAgent.isNullOrEmpty()) userAgentOverride(source.userAgent) }
            .suspendMediaWhenInactive(true)
            .usePrivateMode(source.profile.guarded)
            .contextId(source.profile.contextId)
            .useTrackingProtection(source.options.blockTrackers)
            .allowJavascript(source.options.javascript)
            .build(),
    )

    init {
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, newUrl: String) {
                started = newUrl != "about:blank"
                if (!closed && started) onLoading?.invoke(true)
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                if (!closed && started) onProgress?.invoke(progress)
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                // 窗口刚打开时会先加载一次空白页，不算
                if (closed || !started) return
                onLoading?.invoke(false)
                // 空白的网页不会通知画出了内容
                main.postDelayed({ if (!closed) onShown?.invoke() }, 6000)
                onStop?.invoke(url)
            }

            override fun onSessionStateChange(session: GeckoSession, sessionState: GeckoSession.SessionState) {
                if (!closed && source.profile == Profile.BROWSER && loaded && source.document == null) latest = sessionState
            }
        }
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                session: GeckoSession,
                newUrl: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                // 直接加载的内容，地址就是内容本身，可能有几兆
                if (newUrl == null || newUrl == "about:blank" || newUrl.startsWith("data:")) return
                url = newUrl
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                onBackState?.invoke(canGoBack)
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                onForwardState?.invoke(canGoForward)
            }

            override fun onLoadRequest(session: GeckoSession, load: GeckoSession.NavigationDelegate.LoadRequest): GeckoResult<AllowOrDeny> {
                if (load.isRedirect) redirected = true
                navigating = load.uri
                // 打不开应用自定义的网址（weixin:// 之类）
                val known = SCHEMES.any { load.uri.startsWith(it, true) } ||
                    source.profile == Profile.BROWSER && load.uri.startsWith("moz-extension:", true)
                return if (onNavigate?.invoke(load.uri) == true || !known) GeckoResult.deny() else GeckoResult.allow()
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                // 新窗口就在当前页打开。网址是网页给的，这样打开相当于用户自己输入，所以只认普通网址
                if (uri.startsWith("http:", true) || uri.startsWith("https:", true)) session.loadUri(uri)
                return null
            }

            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                if (!closed) onError?.invoke(describe(uri, error, source.profile))
                return null
            }
        }
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                onTitle?.invoke(title.orEmpty())
            }

            override fun onFirstContentfulPaint(session: GeckoSession) {
                if (!closed && started) onShown?.invoke()
            }

            override fun onFirstComposite(session: GeckoSession) {
                if (!closed && started) onShown?.invoke()
            }

            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                this@Page.fullScreen = fullScreen
                onFullScreen?.invoke(fullScreen)
            }

            override fun onContextMenu(session: GeckoSession, screenX: Int, screenY: Int, element: GeckoSession.ContentDelegate.ContextElement) {
                val image = element.srcUri.takeIf { element.type == GeckoSession.ContentDelegate.ContextElement.TYPE_IMAGE }
                if (element.linkUri != null || image != null) onLongPress?.invoke(element.linkUri, image)
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                onDownload?.invoke(response) ?: response.body?.close()
            }

            override fun onCrash(session: GeckoSession) {
                onError?.invoke("网页内核崩溃了，可能是内存不够")
            }

            override fun onKill(session: GeckoSession) {
                onError?.invoke("内存不够，网页被系统关掉了")
            }
        }
    }

    fun open() = Engine.whenInstalled(::fail) {
        if (closed) return@whenInstalled
        if (source.options.desktop) setDesktop(true)
        Engine.attach(session, this)
        session.open(runtime)
        Engine.whenReady(::fail) { if (!closed) load() }
    }

    private fun load() = when (source.profile) {
        Profile.SCRIPTED -> loadScripted()
        Profile.BROWSER -> loadBrowser()
        Profile.GUARDED_RENDER, Profile.GUARDED_VIEW, Profile.PRIVATE -> loadGuarded()
    }

    /** 改去别的网址 */
    fun navigate(url: String) {
        if (loaded) return session.loadUri(url)
        target = url
        state = null
    }

    /** 恢复这个网页要用的数据，还没加载过时是打开前给的那份 */
    fun state() = latest?.toString() ?: state

    /** 改了之后要刷新才生效 */
    fun setDesktop(on: Boolean) {
        session.settings.userAgentMode = if (on) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        session.settings.viewportMode = if (on) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
    }

    private fun loadBrowser() {
        val saved = state?.let { runCatching { GeckoSession.SessionState.fromString(it) }.getOrNull() }?.takeIf { it.isNotEmpty() }
        when {
            source.document != null -> {
                loaded = true
                loadData(source.document.bytes, source.document.mime)
            }
            saved == null -> loadSource(mapOf(BROWSER_HEADER to "1"))
            // 恢复时不能带请求头，提前告诉扩展下一个打开这个网址的是浏览器的标签
            else -> Engine.ask("restore", JSONObject().put("url", saved[saved.currentIndex].uri)) { answer ->
                if (closed) return@ask
                if (answer.error != null) return@ask fail(answer.error)
                loaded = true
                if (state != null) session.restoreState(saved) else loadSource(mapOf(BROWSER_HEADER to "1"))
            }
        }
    }

    private fun loadScripted() {
        val web = source.url.startsWith("http", true)
        val prepare = JSONObject()
            .put("page", token)
            .put("clear", JSONArray(source.clearCookies))
            .put("url", source.url)
            .put("sniff", onRequest != null)
            .put("cookies", source.cookies.takeIf { web })
            .put("domain", source.cookieDomain)
        if (source.html != null && web) prepare.put("html", source.html)
        Engine.scripted[token] = this
        Engine.ask("prepare", prepare) { answer ->
            if (closed) return@ask
            // 旧的登录没清掉、内容没换上时不能照常打开
            if (answer.error != null) return@ask fail(answer.error)
            cookiesComplete = answer.value == "true"
            if (source.clearCookies.isNotEmpty()) onCookiesCleared?.invoke()
            if (source.html != null && !web) return@ask loadData(source.html)
            loadSource(mapOf(PAGE_HEADER to token))
        }
    }

    /** 扩展确认能管住隐私模式的请求之后才开始加载，否则会直接连出去 */
    private fun loadGuarded() {
        val proxy = JSONObject()
            .put("port", PublicProxy.shared.port)
            .put("username", PublicProxy.shared.username)
            .put("password", PublicProxy.shared.password)
        Engine.ask("guard", proxy) { answer ->
            if (closed) return@ask
            Engine.onRefused += onRefused
            navigating = target
            when {
                answer.value != "true" -> fail("网页内核没有准备好")
                source.html != null -> {
                    loaded = true
                    loadData(source.html)
                }
                else -> loadSource()
            }
        }
    }

    private fun loadSource(extraHeaders: Map<String, String> = emptyMap()) {
        loaded = true
        session.load(
            GeckoSession.Loader()
                .uri(target)
                .additionalHeaders(source.headers + extraHeaders)
                .headerFilter(GeckoSession.HEADER_FILTER_UNRESTRICTED_UNSAFE),
        )
    }

    private fun loadData(html: String) = loadData(html.toByteArray(), HTML)

    private fun loadData(bytes: ByteArray, mime: String) = session.load(GeckoSession.Loader().data(bytes, mime))

    private fun fail(reason: String) {
        if (!closed) onError?.invoke("$reason，请重试")
    }

    /** 网页脚本的结果。[json] 在页面还没准备好时是 "null"；[broken] 表示脚本本身写错了，重试也没有用 */
    class Evaluated(val json: String, val error: String? = null, val broken: Boolean = false)

    /** [timeout] 毫秒内网页没有答复就算失败，0 表示一直等到网页关闭或者跳走 */
    fun eval(js: String, timeout: Long = 0, onResult: (Evaluated) -> Unit) = request(JSONObject().put("js", js), timeout, onResult)

    /** 把当前网页连同样式和图片存成一份 HTML，失败时是 null */
    fun snapshot(onResult: (html: String?) -> Unit) = request(JSONObject().put("snapshot", true), SNAPSHOT_TIMEOUT) {
        if (it.error != null) Log.w("WristWeb", "保存网页失败：${it.error}")
        onResult(it.json.takeIf { html -> it.error == null && html.startsWith("<") })
    }

    private fun request(message: JSONObject, timeout: Long, onResult: (Evaluated) -> Unit) {
        val target = port ?: return onResult(Evaluated("null"))
        val id = pending.add(Evaluated("null", "网页没有响应"), timeout, onResult)
        target.postMessage(message.put("id", id))
    }

    /** 空字符串表示这个网址现在没有 Cookie；null 表示不知道，不能当成已经退出登录 */
    fun cookies(onResult: (String?) -> Unit) {
        if (source.profile != Profile.SCRIPTED || !url.startsWith("http", true)) return onResult(null)
        Engine.ask("cookies", JSONObject().put("url", url)) { answer ->
            onResult(answer.value?.takeIf { answer.error == null && (it.isNotEmpty() || cookiesComplete) })
        }
    }

    fun close() {
        if (closed) return
        closed = true
        if (Engine.scripted.remove(token) != null) Engine.ask("forget", JSONObject().put("page", token)) {}
        Engine.onRefused -= onRefused
        pending.clear()
        if (session.isOpen) session.close()
    }

    override fun onConnect(port: WebExtension.Port) {
        // 内嵌框架里也有一份脚本，只认最外层
        if (!port.sender.isTopLevel) return
        this.port = port
        port.setDelegate(this)
        val hello = JSONObject()
        if (background) hello.put("mute", true)
        if (source.profile == Profile.SCRIPTED) hello.put("page", token)
        if (hello.length() > 0) port.postMessage(hello)
    }

    override fun onPortMessage(message: Any, port: WebExtension.Port) {
        val json = message as? JSONObject ?: return
        pending.answer(
            json.optInt("id"),
            Evaluated(json.optString("result", "null"), json.optString("error").ifEmpty { null }, json.optBoolean("fatal")),
        )
    }

    override fun onDisconnect(port: WebExtension.Port) {
        if (this.port !== port) return
        this.port = null
        // 页面跳走了，之前问的不会再有答复
        pending.failAll(Evaluated("null"))
    }

    companion object {
        const val HTML = "text/html;charset=utf-8"

        /** 扩展凭它认出浏览器的标签，不会发给网站 */
        private const val BROWSER_HEADER = "X-WristWeb-Browser"
        private const val PAGE_HEADER = "X-WristWeb-Page"

        /** 图片多的网页要下载和缩小很久 */
        private const val SNAPSHOT_TIMEOUT = 180_000L
        private const val BLOCKED = "不允许访问内网地址"
        private const val BLOCKED_PRIVATE = "无痕标签页不能访问内网地址，请用普通标签页打开"

        private val SCHEMES = listOf("http:", "https:", "data:", "about:", "blob:", "javascript:")

        private fun blocked(profile: Profile) = if (profile == Profile.PRIVATE) BLOCKED_PRIVATE else BLOCKED

        private fun describe(uri: String?, error: WebRequestError, profile: Profile) = when {
            profile.guarded && PublicProxy.shared.wasBlocked(uri) -> blocked(profile)
            error.category == WebRequestError.ERROR_CATEGORY_NETWORK -> "网络不通（${error.code}）"
            error.category == WebRequestError.ERROR_CATEGORY_SECURITY -> "网站证书有问题（${error.code}）"
            error.category == WebRequestError.ERROR_CATEGORY_URI -> "网址无效（${error.code}）"
            else -> "网页打不开（${error.code}）"
        }
    }
}
