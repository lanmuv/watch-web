package com.wristweb.browser

import android.widget.TextView
import android.widget.Toast
import com.wristweb.Colors
import com.wristweb.Crown
import com.wristweb.R
import com.wristweb.RoundList
import com.wristweb.kernel.Engine
import com.wristweb.kernel.Plugins
import com.wristweb.kernel.Profile
import com.wristweb.kernel.enabledByUser
import com.wristweb.kernel.main
import org.mozilla.geckoview.WebExtension
import java.io.IOException

internal fun BrowserActivity.settingsPage() = list("设置") {
    item("外观", icon = R.drawable.ic_brush) { push { lookPage() } }
    item("浏览", icon = R.drawable.ic_language) { push { browsingPage() } }
    item("表冠", icon = R.drawable.ic_speed) { push { crownPage() } }
    item("更新", icon = R.drawable.ic_system_update) { push { updatePage() } }
    item("高级", icon = R.drawable.ic_tune) { push { advancedPage() } }
}

/** 开关也要进去选，免得滚动时碰到就改了 */
private fun RoundList.switch(browser: BrowserActivity, title: String, on: Boolean, icon: Int, detail: String? = null, onChange: (Boolean) -> Unit) =
    item(title, if (on) "已开启" else "已关闭", icon) {
        browser.choose(title, listOf(true to "开启", false to "关闭"), on, detail) { if (it != on) onChange(it) }
    }

private fun BrowserActivity.crownPage() = list("表冠") {
    item("滚动速度", Crown.SPEEDS.first { it.first == Crown.speed }.second, R.drawable.ic_speed) {
        choose("滚动速度", Crown.SPEEDS, Crown.speed) { Crown.choose(this@crownPage, speed = it) }
    }
    item("滚动方向", if (Crown.reversed) "相反" else "标准", R.drawable.ic_swap_vert) {
        choose("滚动方向", listOf(false to "标准", true to "相反"), Crown.reversed) { Crown.choose(this@crownPage, reversed = it) }
    }
    note("网页和列表都按这里的设置滚动")
}

private fun BrowserActivity.lookPage() = list("外观") {
    item("主题颜色", Colors.theme.name, R.drawable.ic_palette) {
        push {
            list("主题颜色") {
                Colors.THEMES.forEach { theme ->
                    val style = if (theme === Colors.theme) RoundList.Style.ACCENT else RoundList.Style.PLAIN
                    item(theme.name, style = style) { Colors.choose(this@lookPage, theme); recolor(); refresh() }
                }
            }
        }
    }
    item("网页字号", fontLabel(), R.drawable.ic_format_size) { chooseFont() }
    switch(this@lookPage, "网页用深色", library.dark, R.drawable.ic_dark_mode, "网站自己支持深色才有效果") { library.dark = it; applyLook() }
}

private fun BrowserActivity.browsingPage() = list("浏览") {
    item("搜索引擎", library.engine.name, R.drawable.ic_search) {
        push {
            list("搜索引擎") {
                Address.ENGINES.forEach { engine ->
                    val style = if (engine === library.engine) RoundList.Style.ACCENT else RoundList.Style.PLAIN
                    item(engine.name, style = style) { library.engine = engine; back() }
                }
            }
        }
    }
    switch(this@browsingPage, "拦截跟踪和部分广告", library.blockTrackers, R.drawable.ic_shield) { library.blockTrackers = it; reopen() }
    switch(this@browsingPage, "总是用电脑版网页", library.desktop, R.drawable.ic_desktop_windows) { library.desktop = it; reopen() }
    note("完整的广告拦截可以在「插件管理」里装 uBlock Origin")
}

private fun BrowserActivity.advancedPage() = list("高级") {
    switch(this@advancedPage, "运行网页脚本", library.javascript, R.drawable.ic_javascript, "很多网页关掉以后打不开") { library.javascript = it; reopen() }
    item("清除浏览数据", "历史、标签页、登录和缓存", R.drawable.ic_cleaning_services) {
        confirm("清除浏览数据？", "网站都会退出登录。收藏、离线网页和下载的文件会保留", "清除", then = { clearEverything() }) {}
    }
}

/** 要清除的一项。[done] 为 null 时还没清完，否则是出错原因，空字符串是清掉了 */
private class Cleaning(val name: String, private val clear: (onDone: (error: String?) -> Unit) -> Unit) {
    var done: String? = null
        private set

    fun start(onChange: () -> Unit) {
        done = null
        clear {
            done = it.orEmpty()
            onChange()
        }
        onChange()
    }
}

/** 三样分别清，每一样真的清掉了才说清掉了，没清掉的可以单独重试 */
private fun BrowserActivity.clearEverything() {
    fun reason(error: Throwable) = error.message ?: "写不进去"
    val jobs = listOf(
        // 先关网页，免得它又写进新的数据
        Cleaning("标签页") { done -> closeAllTabs { error -> main.post { done(error?.let(::reason)) } } },
        Cleaning("历史记录") { done ->
            background({ if (!library.clearHistory()) throw IOException("手表存储写不进去") }) { done(it.exceptionOrNull()?.let(::reason)) }
        },
        Cleaning("网站登录和缓存") { done -> Engine.clearData(this, Profile.BROWSER, done) },
    )
    fun update() {
        if (!isDestroyed) refresh()
    }
    push {
        list("清除浏览数据") {
            jobs.forEach { job ->
                val error = job.done
                when {
                    error == null -> item(job.name, "正在清除…", R.drawable.ic_cleaning_services) {}
                    error.isEmpty() -> item(job.name, "已清除", R.drawable.ic_check) {}
                    else -> item(job.name, "没有清掉，点这里重试", R.drawable.ic_refresh, RoundList.Style.BUTTON) { job.start(::update) }
                }
            }
            jobs.firstNotNullOfOrNull { it.done?.ifEmpty { null } }?.let { note("原因：$it") }
            if (jobs.all { it.done == "" }) note("全部清除完了")
        }
    }
    jobs.forEach { it.start(::update) }
}

// ---- 更新 ----

internal var release: Result<Updater.Release>? = null

/** 已经查到的新版，没有或者没查过是 null */
internal fun BrowserActivity.newRelease() = release?.getOrNull()?.takeIf { it.code > Updater.version(this).first }

internal fun BrowserActivity.updatePage(): RoundList {
    val (code, name) = Updater.version(this)
    val found = release?.getOrNull()
    val progress = Updater.progress
    var line: TextView? = null
    val page = list("更新") {
        note("当前版本 $name")
        when {
            progress != null -> {
                line = progressItem("正在下载", progress.toString(), R.drawable.ic_system_update) {}
                note("中断了会留着已经下载的部分，下次接着下")
            }
            found == null || found.code <= code -> {
                item("检查更新", icon = R.drawable.ic_refresh, style = RoundList.Style.BUTTON) {
                    Toast.makeText(this@updatePage, "正在检查…", Toast.LENGTH_SHORT).show()
                    Updater.check { release = it; if (!isDestroyed) refresh() }
                }
                release?.fold({ note("已经是最新版本") }, { note("检查失败：${it.message}") })
            }
            else -> {
                item("更新到 ${found.name}", "下载 ${Downloads.size(found.size)}", R.drawable.ic_system_update, RoundList.Style.BUTTON) {
                    Updater.download(this@updatePage, found) { result ->
                        if (isDestroyed) return@download
                        result.fold(
                            { if (!Downloads.install(this@updatePage, it)) toast("允许安装后，再点一次更新") },
                            { toast("更新失败：${it.message}") },
                        )
                        refresh()
                    }
                    refresh()
                }
                if (found.notes.isNotBlank()) note(found.notes)
            }
        }
        switch(this@updatePage, "有新版时提示", library.remindUpdate, R.drawable.ic_history, "每天最多查一次，在首页提示") { library.remindUpdate = it }
    }
    // 只改进度那一行，下完了才重画
    if (progress != null) page.everySecond {
        val now = Updater.progress
        if (now != null) line?.text = now.toString() else page.later(::refresh)
        now != null
    }
    return page
}

// ---- 插件 ----

private class Suggestion(val name: String, val summary: String, val id: String, slug: String) {
    val url = "https://addons.mozilla.org/firefox/downloads/latest/$slug/latest.xpi"
}

private val SUGGESTIONS = listOf(
    Suggestion("uBlock Origin", "拦截广告", "uBlock0@raymondhill.net", "ublock-origin"),
    Suggestion("Dark Reader", "把网页变成深色", "addon@darkreader.org", "darkreader"),
    Suggestion("沉浸式翻译", "双语对照翻译网页", "{5efceaa7-f3a2-4e59-a54b-85319448e305}", "immersive-translate"),
    Suggestion("暴力猴", "运行用户脚本", "{aecec67f-0d10-4fa7-b7c7-609a2db280cf}", "violentmonkey"),
)

private const val STORE = "https://addons.mozilla.org/zh-CN/android/"

/** 读取插件要等内核启动，读完后重画 */
private var plugins: List<WebExtension>? = null

private var pluginError: String? = null

private fun BrowserActivity.reloadPlugins() = Engine.whenInstalled(
    onFail = {
        pluginError = it
        if (!isDestroyed) refresh()
    },
) {
    Plugins.list {
        plugins = it
        if (!isDestroyed) refresh()
    }
}

private fun BrowserActivity.loadPlugins() {
    plugins = null
    pluginError = null
    Engine.start(this)
    reloadPlugins()
}

internal fun BrowserActivity.openPlugins() {
    plugins = null
    pluginError = null
    push { pluginsPage() }
    loadPlugins()
}

private fun BrowserActivity.pluginsPage(): RoundList {
    return list("插件管理") {
        val error = pluginError
        if (error != null) {
            note(error)
            return@list item("重试", icon = R.drawable.ic_refresh, style = RoundList.Style.BUTTON) { loadPlugins(); refresh() }
        }
        val installed = plugins ?: return@list note("正在启动网页内核…")
        installed.forEach { plugin ->
            item(plugin.metaData.name.orEmpty(), if (plugin.enabledByUser) "已启用" else "已停用", R.drawable.ic_extension) {
                push { pluginPage(plugin) }
            }
        }
        val more = SUGGESTIONS.filter { s -> installed.none { it.id == s.id } }
        if (more.isNotEmpty()) section("推荐")
        more.forEach { s ->
            item(s.name, s.summary, R.drawable.ic_add) { installPlugin(s.url) }
        }
        item("更多插件", "Firefox 附加组件网站", R.drawable.ic_language) { openInTab(STORE) }
        note("插件比较占内存，建议只装一两个")
    }
}

internal fun BrowserActivity.installPlugin(url: String) {
    toast("正在下载插件…")
    Plugins.install(url) { error ->
        if (error != null) toast(error)
        if (!isDestroyed) reloadPlugins()
    }
}

private fun BrowserActivity.pluginPage(plugin: WebExtension): RoundList = list(plugin.metaData.name.orEmpty()) {
    val on = plugin.enabledByUser
    note("版本 ${plugin.metaData.version}")
    Plugins.actions[plugin.id]?.takeIf { on }?.let { action ->
        item("打开插件", icon = R.drawable.ic_open_in_new, style = RoundList.Style.BUTTON) { action.click() }
    }
    val options = plugin.metaData.optionsPageUrl
    if (on && !options.isNullOrEmpty()) item("插件设置", icon = R.drawable.ic_settings) { openInTab(options) }
    item(if (on) "停用" else "启用", icon = R.drawable.ic_extension) {
        Plugins.setEnabled(plugin, !on) { back(); reloadPlugins() }
    }
    item("卸载", icon = R.drawable.ic_delete) {
        confirm("卸载这个插件？", plugin.metaData.name, "卸载") {
            Plugins.uninstall(plugin) { reloadPlugins() }
            back()
        }
    }
    plugin.metaData.description?.takeIf { it.isNotBlank() }?.let { note(it) }
}
