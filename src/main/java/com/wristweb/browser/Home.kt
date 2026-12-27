package com.wristweb.browser

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.wristweb.Colors
import com.wristweb.R
import com.wristweb.RoundList
import com.wristweb.dp

/** 首页的三页：收藏、搜索、菜单 */
internal fun BrowserActivity.homePages(): List<View> = listOf(favoritesHome(), searchPage(), menuPage())

private fun BrowserActivity.favoritesHome() = RoundList(this, null).apply {
    title("收藏")
    val pages = library.favorites
    if (pages.isEmpty()) note("还没有收藏。看网页时在菜单里点「收藏」，以后在这里一点就开")
    pages.take(FAVORITES).forEach { favorite(this@favoritesHome, it) }
    if (pages.size > FAVORITES) item("全部收藏", "${pages.size} 个", R.drawable.ic_star) { push { favoritesPage() } }
    if (pages.isNotEmpty()) note("长按删除")
}

/** 首页每次回来都要重新画，太多会慢 */
private const val FAVORITES = 30

internal fun BrowserActivity.tabsPage(): RoundList = list("标签页") {
    item("添加标签页", icon = R.drawable.ic_add, style = RoundList.Style.BUTTON) { askAddress("", newTab = true) }
    privateTab?.let { tab -> item("无痕标签页", Address.host(tab.url), R.drawable.ic_private, onLongClick = ::closePrivate) { show(tab) } }
    if (tabs.all.isEmpty()) note("没有打开的标签页")
    tabs.all.forEach { tab(this@tabsPage, it) }
    if (tabs.all.isNotEmpty()) note("长按关闭")
    undo(this@tabsPage)
    if (privateTab == null) item("无痕浏览", "不留记录，关掉就清除", R.drawable.ic_private) { askAddress("", newTab = true, private = true) }
}

/** 关错了能恢复，所以长按直接关，不再询问 */
private fun RoundList.tab(browser: BrowserActivity, tab: Tab) =
    item(browser.name(tab), Address.host(tab.url), R.drawable.ic_tab, onLongClick = {
        browser.closeTab(tab)
        browser.refresh()
    }) { browser.show(tab) }

private fun RoundList.undo(browser: BrowserActivity) {
    val last = browser.tabs.closed.firstOrNull() ?: return
    item("恢复关掉的标签页", browser.name(last), R.drawable.ic_undo) { browser.restoreTab(last) }
}

private fun RoundList.favorite(browser: BrowserActivity, page: Bookmark) =
    item(page.title, Address.host(page.url), R.drawable.ic_star, onLongClick = {
        browser.confirm("删除这个收藏？", page.title, "删除") { browser.library.toggleFavorite(page) }
    }) { browser.openInTab(page.url) }

private fun BrowserActivity.searchPage() = FrameLayout(this).apply {
    val metrics = resources.displayMetrics
    val h = metrics.heightPixels
    val w = metrics.widthPixels
    addView(
        TextView(context).apply {
            text = "腕上浏览器"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        },
        FrameLayout.LayoutParams(-1, -2).apply { topMargin = (h * 0.17f).toInt() },
    )
    fun button(label: String, icon: Int, color: Int, textColor: Int, onClick: () -> Unit) = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        setPadding(context.dp(18), 0, context.dp(18), 0)
        background = GradientDrawable().apply { cornerRadius = h / 2f; setColor(color) }
        contentDescription = label
        setOnClickListener { onClick() }
        val image = ImageView(context).apply {
            setImageResource(icon)
            setColorFilter(textColor)
        }
        addView(image, LinearLayout.LayoutParams(context.dp(20), context.dp(20)).apply { marginEnd = context.dp(8) })
        val text = TextView(context).apply {
            text = label
            textSize = 14f
            setTextColor(textColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(text, LinearLayout.LayoutParams(-2, -2))
    }
    addView(
        button("搜索或输入网址", R.drawable.ic_search, Colors.accent, Colors.onAccent) { askAddress("", newTab = true) },
        FrameLayout.LayoutParams((w * 0.86f).toInt(), (h * 0.22f).toInt(), Gravity.CENTER_HORIZONTAL).apply { topMargin = (h * 0.34f).toInt() },
    )
    val last = tabs.all.firstOrNull()
    val hidden = privateTab
    val next = if (hidden != null) button("继续无痕浏览", R.drawable.ic_private, Colors.SURFACE, Color.WHITE) { show(hidden) }
    else if (last == null) button("收藏", R.drawable.ic_star, Colors.SURFACE, Color.WHITE) { turnTo(0) }
    else button("继续浏览 · ${Address.host(last.url)}", R.drawable.ic_tab, Colors.SURFACE, Color.WHITE) { show(last) }
    // 下面留给表示第几页的圆点
    val bottom = minOf((h * 0.8f).toInt(), h - context.dp(22))
    val top = (h * 0.6f).toInt()
    addView(next, FrameLayout.LayoutParams((w * 0.7f).toInt(), bottom - top, Gravity.CENTER_HORIZONTAL).apply { topMargin = top })
}

private fun BrowserActivity.menuPage() = RoundList(this, null).apply {
    title("菜单")
    newRelease()?.let { item("有新版 ${it.name}", "点这里更新", R.drawable.ic_system_update, RoundList.Style.BUTTON) { push { updatePage() } } }
    item("标签页", if (tabs.all.isEmpty()) null else "${tabs.all.size} 个", R.drawable.ic_tab) { push { tabsPage() } }
    if (privateTab == null) item("无痕浏览", "不留记录，关掉就清除", R.drawable.ic_private) { askAddress("", newTab = true, private = true) }
    else item("关闭无痕标签页", "登录和记录一起清除", R.drawable.ic_private) { closePrivate() }
    item("历史记录", icon = R.drawable.ic_history) { push { historyPage() } }
    item("离线网页", icon = R.drawable.ic_download_for_offline) { openOfflineList() }
    item("下载内容", icon = R.drawable.ic_cloud_download) { push { downloadsPage() } }
    item("插件管理", icon = R.drawable.ic_extension) { openPlugins() }
    item("设置", icon = R.drawable.ic_settings) { push { settingsPage() } }
}

private fun BrowserActivity.favoritesPage() = list("收藏") {
    val pages = library.favorites
    if (pages.isEmpty()) note("还没有收藏。看网页时在菜单里点「收藏」")
    pages.forEach { favorite(this@favoritesPage, it) }
    if (pages.isNotEmpty()) note("长按删除")
}

private fun BrowserActivity.historyPage() = list("历史记录") {
    val pages = library.history
    if (pages.isEmpty()) note("还没有历史记录")
    pages.forEach { page ->
        item(page.title, Address.host(page.url), onLongClick = {
            confirm("删除这条记录？", page.title, "删除") { library.forget(page.url) }
        }) { openInTab(page.url) }
    }
    if (pages.isNotEmpty()) item("清空历史记录", icon = R.drawable.ic_delete) {
        confirm("清空历史记录？", null, "清空") {
            background({ library.clearHistory() }) {
                if (it.getOrDefault(false)) refresh() else toast("历史记录没有清掉：手表存储写不进去")
            }
        }
    }
}

/** 每一份都要读文件，在后台读完再列出来 */
private var saved: List<Pair<Offline.Saved, Long>>? = null

private fun BrowserActivity.openOfflineList() {
    saved = null
    push { offlinePage() }
    background({ offline.all.map { it to it.file.length() } }) {
        saved = it.getOrDefault(emptyList())
        refresh()
    }
}

private fun BrowserActivity.offlinePage() = list("离线网页") {
    val pages = saved ?: return@list note("正在读取…")
    if (pages.isEmpty()) note("看网页时在菜单里点「保存离线网页」，没有网络也能看")
    pages.forEach { (page, size) ->
        item(page.title, "${Downloads.size(size)} · ${Address.host(page.url)}", R.drawable.ic_download_for_offline, onLongClick = {
            confirm("删除这个离线网页？", page.title, "删除") {
                offline.delete(page)
                saved = saved?.filter { it.first !== page }
            }
        }) { openOffline(page) }
    }
    if (pages.isNotEmpty()) note("长按可以删除")
}

internal fun BrowserActivity.downloadsPage(): RoundList {
    val running = Downloads.running.toList()
    val lines = ArrayList<TextView>()
    val page = list("下载内容") {
        val files = Downloads.files(this@downloadsPage)
        if (running.isEmpty() && files.isEmpty()) note("网页里下载的文件会放在这里")
        running.forEach { job ->
            lines += progressItem(job.name, job.progress, R.drawable.ic_cloud_download) {
                confirm("取消这个下载？", job.name, "取消下载") { job.cancelled = true }
            }
        }
        files.forEach { file ->
            item(file.name, Downloads.size(file.length()), R.drawable.ic_cloud_download, onLongClick = {
                confirm("删除这个文件？", file.name, "删除") { file.delete() }
            }) { openFile(file) }
        }
        if (files.isNotEmpty()) note("长按可以删除")
    }
    // 下载过程中只改进度那几行字，下完或者多了一个时才重新列文件
    if (running.isNotEmpty()) page.everySecond {
        val same = Downloads.running.toList() == running
        if (same) running.forEachIndexed { i, job -> lines[i].text = job.progress } else page.later(::refresh)
        same
    }
    return page
}

/** 手机扫码打开同一个网址 */
internal fun BrowserActivity.phonePage(url: String) = list("用手机接着看") {
    // 码太密手表屏幕上扫不出来
    val code = if (url.length <= 500) QrCode.bitmap(url, (resources.displayMetrics.widthPixels * 0.62f).toInt()) else null
    if (code == null) return@list note("这个网址太长，做成二维码扫不出来。可以复制网址，再用别的办法发到手机")
    val image = ImageView(this@phonePage).apply {
        setImageBitmap(code)
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = "二维码"
        keepScreenOn = true
    }
    view(image)
    centerLast()
    note("只传网址，不带登录状态。需要登录的网页要在手机上重新登录")
}
