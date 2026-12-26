package com.wristweb.kernel

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoWebExecutor
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequest
import java.io.File

internal val main = Handler(Looper.getMainLooper())

/** 内核只启动一次，所有回调都在主线程 */
internal object Engine {
    private var runtime: GeckoRuntime? = null
    private var bridge: WebExtension? = null
    private var background: WebExtension.Port? = null
    private var waiting = mutableListOf<() -> Unit>()
    private var waitingBridge = mutableListOf<() -> Unit>()
    private val replies = Replies<Answer>(REPLY_TIMEOUT)

    /** 网页区域占屏幕宽度的比例 */
    const val VIEW_WIDTH = 0.86f

    /** 扩展的答复。[error] 不为 null 时没有办成，这时 [value] 没有意义 */
    class Answer(val value: String?, val error: String? = null)

    /** 正开着的 [Profile.SCRIPTED] 网页，按标识区分：几个可能同时开着，消息只交给对应的那个 */
    val scripted = HashMap<String, Page>()

    /** 受限网页的主页面被扩展拦下了 */
    val onRefused = mutableSetOf<(url: String) -> Unit>()

    fun start(context: Context): GeckoRuntime {
        runtime?.let { return it }
        val app = context.applicationContext
        // 手表内存小：所有网页共用一个进程，少留缓存。
        // 关掉 WebRTC 和 WebTransport：它们不走代理，会绕过 PublicProxy；代理失败时也不许改成直连。
        // 允许自动播放：听书的网页要等它自己去请求音频，才能拿到地址；后台网页由扩展静音
        val config = File(app.filesDir, "gecko.yaml")
        config.writeText(
            """
            prefs:
              dom.ipc.processCount: 1
              dom.ipc.processPrelaunch.enabled: false
              fission.autostart: false
              browser.sessionhistory.max_total_viewers: 0
              browser.cache.memory.capacity: 4096
              media.autoplay.default: 0
              media.autoplay.blocking_policy: 0
              media.preload.default: 2
              media.preload.default.cellular: 2
              media.peerconnection.enabled: false
              network.webtransport.enabled: false
              network.proxy.failover_direct: false
              security.data_uri.block_toplevel_data_uri_navigations: false
            """.trimIndent(),
        )
        // 网页按至少 320 像素宽设计，手表按原密度只有 230 左右，会挤成一列
        val metrics = app.resources.displayMetrics
        val density = minOf(metrics.density, metrics.widthPixels * VIEW_WIDTH / 320f)
        val settings = GeckoRuntimeSettings.Builder()
            .configFilePath(config.path)
            .displayDensityOverride(density)
            .displayDpiOverride((density * 160).toInt())
            .inputAutoZoomEnabled(false)
            .forceUserScalableEnabled(true)
            // 让附加组件网站上的安装按钮能用
            .extensionsWebAPIEnabled(true)
            .build()
        return GeckoRuntime.create(app, settings).also {
            runtime = it
            val controller = it.webExtensionController
            controller.ensureBuiltIn("resource://android/assets/bridge/", "bridge@wristweb").accept { extension ->
                // 受限网页在隐私模式里打开，扩展要另外授权才管得到。授权会重启扩展，只在第一次做
                if (extension!!.metaData.allowedInPrivateBrowsing) installed(extension)
                else controller.setAllowedInPrivateBrowsing(extension, true).accept { installed(it!!) }
            }
        }
    }

    private fun installed(extension: WebExtension) {
        extension.setMessageDelegate(BackgroundPort, "background")
        // 先把插件开关好再打开网页
        Plugins.start(requireNotNull(runtime).webExtensionController) {
            bridge = extension
            val blocks = waitingBridge
            waitingBridge = mutableListOf()
            blocks.forEach { it() }
        }
    }

    /** 文字放大多少、让网页用深色还是浅色，对所有网页生效 */
    fun setLook(fontScale: Float, dark: Boolean) {
        val settings = runtime?.settings ?: return
        settings.setFontSizeFactor(fontScale)
        settings.preferredColorScheme = if (dark) GeckoRuntimeSettings.COLOR_SCHEME_DARK else GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
    }

    /** 下载一个文件，不带浏览器的登录信息 */
    fun fetch(context: Context, url: String, referrer: String) =
        GeckoWebExecutor(start(context)).fetch(WebRequest.Builder(url).referrer(referrer).build())

    /** 清掉这份数据里的 Cookie、缓存和网站存储 */
    fun clearData(context: Context, profile: Profile) =
        start(context).storageController.clearDataForSessionContext(requireNotNull(profile.contextId))

    /** 扩展装好后执行。这时后台脚本还没运行：内核要等第一个窗口打开之后才启动它 */
    fun whenInstalled(block: () -> Unit) {
        if (bridge != null) block() else waitingBridge += block
    }

    /** 扩展的后台脚本运行起来后执行。必须先打开过窗口，否则一直等不到 */
    fun whenReady(block: () -> Unit) {
        if (background != null) block() else waiting += block
    }

    fun attach(session: GeckoSession, delegate: WebExtension.MessageDelegate) =
        session.webExtensionController.setMessageDelegate(bridge!!, delegate, "page")

    /** [onReply] 一定会执行，而且只执行一次：扩展断开或者太久没有答复时带着原因 */
    fun ask(type: String, data: JSONObject = JSONObject(), onReply: (Answer) -> Unit) {
        val port = background ?: return onReply(Answer(null, "内置扩展没有运行"))
        val id = replies.add(Answer(null, "内置扩展没有响应"), onReply = onReply)
        port.postMessage(data.put("type", type).put("id", id))
    }

    private object BackgroundPort : WebExtension.MessageDelegate, WebExtension.PortDelegate {
        override fun onConnect(port: WebExtension.Port) {
            background = port
            port.setDelegate(this)
            val blocks = waiting
            waiting = mutableListOf()
            blocks.forEach { it() }
        }

        override fun onPortMessage(message: Any, port: WebExtension.Port) {
            val json = message as? JSONObject ?: return
            when (json.optString("type")) {
                "request" -> scripted[json.optString("page")]?.onRequest?.invoke(json.optString("url"))
                "refused" -> onRefused.toList().forEach { it(json.optString("url")) }
                "replaceFailed" -> scripted[json.optString("page")]?.onReplaceFailed()
                "reply" -> replies.answer(
                    json.optInt("id"),
                    Answer(if (json.isNull("result")) null else json.optString("result"), json.optString("error").ifEmpty { null }),
                )
            }
        }

        override fun onDisconnect(port: WebExtension.Port) {
            if (background !== port) return
            background = null
            // 之前问的不会再有答复
            replies.failAll(Answer(null, "内置扩展断开了"))
        }
    }

    private const val REPLY_TIMEOUT = 15_000L
}
