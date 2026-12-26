package com.wristweb.browser

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.wristweb.Colors
import com.wristweb.R
import com.wristweb.dp

/** 首页的三页：快速访问、搜索、菜单 */
internal fun BrowserActivity.homePages(): List<View> = listOf(quickPage(), searchPage(), menuPage())

private fun BrowserActivity.quickPage() = RoundList(this, null).apply {
    title("快速访问")
    item("添加标签页", icon = R.drawable.ic_add, style = RoundList.Style.BUTTON) { askAddress("", newTab = true) }
    if (tabs.all.isNotEmpty()) section("标签页")
    tabs.all.forEach { tab ->
        item(tab.title.ifBlank { Address.host(tab.url) }, Address.host(tab.url), R.drawable.ic_tab, onLongClick = {
            confirm("关闭这个标签页？", tab.title.ifBlank { tab.url }, "关闭") { closeTab(tab) }
        }) { show(tab) }
    }
    val favorites = library.favorites
    if (favorites.isNotEmpty()) section("收藏")
    favorites.forEach { page -> favorite(this@quickPage, page) }
    if (tabs.all.isNotEmpty() || favorites.isNotEmpty()) note("长按可以关闭或删除")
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
    addView(
        TextView(context).apply {
            text = "搜点什么"
            textSize = 14f
            setTextColor(Colors.DIM)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(20), 0, context.dp(20), 0)
            background = GradientDrawable().apply { cornerRadius = h / 2f; setColor(Colors.SURFACE) }
            setOnClickListener { askAddress("", newTab = true) }
        },
        FrameLayout.LayoutParams((w * 0.86f).toInt(), (h * 0.2f).toInt(), Gravity.CENTER_HORIZONTAL).apply { topMargin = (h * 0.35f).toInt() },
    )
    addView(
        ImageView(context).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(Colors.onAccent)
            contentDescription = "搜索"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(0, context.dp(11), 0, context.dp(24))
            background = GradientDrawable().apply { cornerRadius = h * 0.12f; setColor(Colors.accent) }
            setOnClickListener { askAddress("", newTab = true) }
        },
        FrameLayout.LayoutParams((w * 0.55f).toInt(), (h * 0.24f).toInt(), Gravity.CENTER_HORIZONTAL).apply { topMargin = (h * 0.745f).toInt() },
    )
}

private fun BrowserActivity.menuPage() = RoundList(this, null).apply {
    title("菜单")
    item("收藏", icon = R.drawable.ic_star) { push { favoritesPage() } }
    item("历史记录", icon = R.drawable.ic_history) { push { historyPage() } }
    item("离线网页", icon = R.drawable.ic_download_for_offline) { push { offlinePage() } }
    item("下载内容", icon = R.drawable.ic_cloud_download) { push { downloadsPage() } }
    item("插件管理", icon = R.drawable.ic_extension) { openPlugins() }
    item("设置", icon = R.drawable.ic_settings) { push { settingsPage() } }
}

private fun BrowserActivity.favoritesPage() = list("收藏") {
    val pages = library.favorites
    if (pages.isEmpty()) note("还没有收藏。看网页时在菜单里点「收藏」")
    pages.forEach { favorite(this@favoritesPage, it) }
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
        confirm("清空历史记录？", null, "清空") { library.clearHistory() }
    }
}

private fun BrowserActivity.offlinePage() = list("离线网页") {
    val pages = offline.all
    if (pages.isEmpty()) note("看网页时在菜单里点「保存离线网页」，没有网络也能看")
    pages.forEach { page ->
        item(page.title, "${Downloads.size(page.file.length())} · ${Address.host(page.url)}", R.drawable.ic_download_for_offline, onLongClick = {
            confirm("删除这个离线网页？", page.title, "删除") { offline.delete(page) }
        }) { openOffline(page) }
    }
    if (pages.isNotEmpty()) note("长按可以删除")
}

private fun BrowserActivity.downloadsPage(): RoundList {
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
