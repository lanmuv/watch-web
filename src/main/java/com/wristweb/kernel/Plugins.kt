package com.wristweb.kernel

import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController

/**
 * 用户自己装的 Firefox 插件。
 * 插件对所有普通网页都生效，所以只在浏览器打开时启用，给别的应用读网页时停用；受限网页在隐私模式里，插件一律管不到。
 */
internal object Plugins {
    private var controller: WebExtensionController? = null
    private var active = false

    /** 浏览器打开时设置，用来询问用户和显示插件的页面 */
    var host: Host? = null

    /** 插件在工具栏上的按钮，点它会打开插件的小窗口 */
    val actions = HashMap<String, WebExtension.Action>()

    interface Host {
        fun confirm(plugin: WebExtension, permissions: List<String>, answer: (Boolean) -> Unit)
        /** 打开一个网页，返回它的窗口 */
        fun openTab(url: String?)
        /** 显示插件的小窗口，返回已经打开的窗口 */
        fun openPopup(plugin: WebExtension): GeckoSession?
    }

    fun start(controller: WebExtensionController, onReady: () -> Unit) {
        this.controller = controller
        controller.promptDelegate = object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<WebExtension.PermissionPromptResponse> {
                val result = GeckoResult<WebExtension.PermissionPromptResponse>()
                ask(extension, permissions, origins) { result.complete(WebExtension.PermissionPromptResponse(it, false, false)) }
                return result
            }

            override fun onUpdatePrompt(extension: WebExtension, permissions: Array<String>, origins: Array<String>, data: Array<String>) =
                allow(extension, permissions, origins)

            override fun onOptionalPrompt(extension: WebExtension, permissions: Array<String>, origins: Array<String>, data: Array<String>) =
                allow(extension, permissions, origins)

            private fun allow(extension: WebExtension, permissions: Array<String>, origins: Array<String>): GeckoResult<AllowOrDeny> {
                val result = GeckoResult<AllowOrDeny>()
                ask(extension, permissions, origins) { result.complete(if (it) AllowOrDeny.ALLOW else AllowOrDeny.DENY) }
                return result
            }

            private fun ask(extension: WebExtension, permissions: Array<String>, origins: Array<String>, answer: (Boolean) -> Unit) =
                host?.confirm(extension, permissions.toList() + origins, answer) ?: answer(false)
        }
        apply(onReady)
    }

    /** 浏览器打开时启用，离开时停用。用户自己关掉的不受影响 */
    fun setActive(on: Boolean) {
        if (active == on) return
        active = on
        if (controller != null) apply {}
    }

    private fun apply(onDone: () -> Unit) {
        val controller = controller ?: return onDone()
        list { plugins ->
            var left = plugins.size
            if (left == 0) return@list onDone()
            val finish = { if (--left == 0) onDone() }
            for (plugin in plugins) {
                val source = WebExtensionController.EnableSource.APP
                val blocked = plugin.metaData.disabledFlags and WebExtension.DisabledFlags.APP != 0
                if (blocked != active) {
                    watch(plugin)
                    finish()
                } else {
                    (if (active) controller.enable(plugin, source) else controller.disable(plugin, source))
                        .accept({ it?.let(::watch); finish() }, { finish() })
                }
            }
        }
    }

    private fun watch(plugin: WebExtension) {
        plugin.setActionDelegate(object : WebExtension.ActionDelegate {
            override fun onBrowserAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action) {
                if (session == null) actions[extension.id] = action
            }

            override fun onTogglePopup(extension: WebExtension, action: WebExtension.Action) = popup(extension)
            override fun onOpenPopup(extension: WebExtension, action: WebExtension.Action) = popup(extension)
            private fun popup(extension: WebExtension) = host?.openPopup(extension)?.let { GeckoResult.fromValue(it) }
        })
        plugin.tabDelegate = object : WebExtension.TabDelegate {
            override fun onNewTab(extension: WebExtension, details: WebExtension.CreateTabDetails): GeckoResult<GeckoSession>? {
                host?.openTab(details.url)
                return null
            }

            override fun onOpenOptionsPage(extension: WebExtension) {
                host?.openTab(extension.metaData.optionsPageUrl)
            }
        }
    }

    fun list(onResult: (List<WebExtension>) -> Unit) {
        val controller = controller ?: return onResult(emptyList())
        controller.list().accept(
            { all -> onResult(all.orEmpty().filterNot { it.isBuiltIn }.sortedBy { it.metaData.name }) },
            { onResult(emptyList()) },
        )
    }

    /** [onResult] 的参数是出错原因，成功或者用户自己取消时为 null */
    fun install(url: String, onResult: (error: String?) -> Unit) {
        val controller = controller ?: return onResult("网页内核还没启动")
        controller.install(url).accept(
            { plugin -> plugin?.let(::watch); onResult(null) },
            { error -> onResult(describe(error)) },
        )
    }

    private fun describe(error: Throwable?) = when ((error as? WebExtension.InstallException)?.code) {
        WebExtension.InstallException.ErrorCodes.ERROR_USER_CANCELED -> null
        WebExtension.InstallException.ErrorCodes.ERROR_NETWORK_FAILURE -> "网络不通，没有下载下来"
        WebExtension.InstallException.ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED -> "这个插件没有 Mozilla 的签名，不能装"
        WebExtension.InstallException.ErrorCodes.ERROR_INCOMPATIBLE -> "这个插件不支持当前的内核版本"
        else -> "安装失败：${error?.message}"
    }

    fun setEnabled(plugin: WebExtension, on: Boolean, onDone: () -> Unit) {
        val controller = controller ?: return
        val source = WebExtensionController.EnableSource.USER
        (if (on) controller.enable(plugin, source) else controller.disable(plugin, source)).accept({ it?.let(::watch); onDone() }, { onDone() })
    }

    fun uninstall(plugin: WebExtension, onDone: () -> Unit) {
        actions -= plugin.id
        controller?.uninstall(plugin)?.accept({ onDone() }, { onDone() })
    }

    /** 插件要知道用户正在看哪个网页 */
    fun setCurrent(session: GeckoSession, on: Boolean) {
        controller?.setTabActive(session, on)
    }
}

/** 用户自己关掉的，和离开浏览器时临时停用的不同 */
internal val WebExtension.enabledByUser get() = metaData.disabledFlags and WebExtension.DisabledFlags.USER == 0
