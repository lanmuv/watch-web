package com.wristweb.browser

import android.content.Context
import com.wristweb.kernel.ViewOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.reflect.KProperty

internal data class Bookmark(val url: String, val title: String)

/** 收藏、历史和设置，存在本机 */
internal class Library(context: Context) {

    private val store = context.getSharedPreferences("browser", Context.MODE_PRIVATE)

    val favorites get() = read(FAVORITES)
    val history get() = read(HISTORY)

    var fontScale: Float
        get() = store.getFloat(FONT, 1f)
        set(value) = store.edit().putFloat(FONT, value).apply()

    var engine: SearchEngine
        get() = store.getString("engine", null).let { name -> Address.ENGINES.find { it.name == name } } ?: Address.ENGINES[0]
        set(value) = store.edit().putString("engine", value.name).apply()

    var dark by Switch(true)
    var desktop by Switch(false)
    var blockTrackers by Switch(true)
    var javascript by Switch(true)

    val options get() = ViewOptions(desktop, blockTrackers, javascript)

    private inner class Switch(private val default: Boolean) {
        operator fun getValue(owner: Library, property: KProperty<*>) = store.getBoolean(property.name, default)
        operator fun setValue(owner: Library, property: KProperty<*>, value: Boolean) = store.edit().putBoolean(property.name, value).apply()
    }

    fun isFavorite(url: String) = favorites.any { it.url == url }

    fun toggleFavorite(page: Bookmark) {
        val others = favorites.filter { it.url != page.url }
        write(FAVORITES, if (others.size == favorites.size) listOf(page) + others else others)
    }

    fun visit(page: Bookmark) = write(HISTORY, (listOf(page) + history.filter { it.url != page.url }).take(MAX_HISTORY))

    fun forget(url: String) = write(HISTORY, history.filter { it.url != url })

    fun clearHistory() = write(HISTORY, emptyList())

    private fun read(key: String): List<Bookmark> =
        JSONArray(store.getString(key, "[]")).objects().map { Bookmark(it.getString("url"), it.getString("title")) }

    private fun write(key: String, pages: List<Bookmark>) {
        val array = JSONArray(pages.map { JSONObject().put("url", it.url).put("title", it.title) })
        store.edit().putString(key, array.toString()).apply()
    }

    private companion object {
        const val FAVORITES = "favorites"
        const val HISTORY = "history"
        const val FONT = "fontScale"
        const val MAX_HISTORY = 100
    }
}

internal fun JSONArray.objects() = List(length()) { getJSONObject(it) }

/** 一个标签页。手表内存小，只有正在看的那个真的开着，其余只留 [state]，切回来时恢复 */
internal data class Tab(val id: Long, var url: String, var title: String, var state: String? = null)

/**
 * 所有标签页，最近看过的在前。改动先记在内存里，[save] 时有变化才写文件。
 * 写文件在 [disk] 里依次进行，所以后写的总是新的；写不进去时 [onError] 收到原因，原来的文件不动，下次 [save] 再试。
 */
internal class Tabs(private val file: File, private val disk: Executor, private val onError: (Throwable) -> Unit) {
    @Volatile private var changed = false
    private val tabs = runCatching {
        JSONArray(file.readText()).objects()
            .map { Tab(it.getLong("id"), it.getString("url"), it.getString("title"), it.optString("state").ifEmpty { null }) }
    }.getOrDefault(emptyList()).toMutableList()

    val all: List<Tab> get() = tabs

    fun find(id: Long) = tabs.find { it.id == id }

    /** 同一个网址已经开着就用原来的 */
    fun open(url: String) = tabs.find { it.url == url } ?: Tab(System.currentTimeMillis(), url, "").also {
        tabs.add(0, it)
        changed = true
    }

    fun touch(tab: Tab) {
        if (tabs.firstOrNull() === tab) return
        tabs.removeAll { it === tab }
        tabs.add(0, tab)
        while (tabs.size > MAX) tabs.removeAt(tabs.lastIndex)
        changed = true
    }

    /** 记下看到哪里了 */
    fun update(tab: Tab, url: String, title: String, state: String?) {
        if (tab.url == url && tab.title == title && tab.state == state) return
        tab.url = url
        tab.title = title
        tab.state = state
        changed = true
    }

    fun close(tab: Tab) {
        if (tabs.removeAll { it === tab }) changed = true
        save()
    }

    fun clear() {
        if (tabs.isNotEmpty()) changed = true
        tabs.clear()
        save()
    }

    fun save() {
        if (!changed) return
        changed = false
        val copy = tabs.map { it.copy() }
        disk.execute {
            runCatching { write(copy) }.onFailure {
                changed = true
                onError(it)
            }
        }
    }

    private fun write(tabs: List<Tab>) {
        val array = JSONArray(
            tabs.map {
                // 有的网站往历史记录里塞很多数据，太大就只留网址
                JSONObject().put("id", it.id).put("url", it.url).put("title", it.title).put("state", it.state?.takeIf { s -> s.length < 200_000 })
            },
        )
        val part = File(file.path + ".part")
        part.writeText(array.toString())
        if (!part.renameTo(file)) throw IOException("${file.name} 换不成新的")
    }

    private companion object {
        const val MAX = 8
    }
}

/** 保存下来不联网也能看的网页，每个一份 HTML，标题和网址记在旁边 */
internal class Offline(private val folder: File) {
    class Saved(val file: File, val title: String, val url: String)

    init {
        folder.mkdirs()
    }

    val all: List<Saved>
        get() = folder.listFiles { f -> f.extension == "json" }.orEmpty().sortedByDescending { it.name }.mapNotNull { info ->
            runCatching {
                val json = JSONObject(info.readText())
                Saved(File(folder, info.nameWithoutExtension + ".html"), json.getString("title"), json.getString("url"))
            }.getOrNull()?.takeIf { it.file.isFile }
        }

    /** 新的一份完整写好后才删旧的。[all] 只认 json，所以它最后出现，中途失败时旧的照样能看 */
    fun save(title: String, url: String, html: String) {
        val old = all.filter { it.url == url }
        val name = generateSequence(System.currentTimeMillis()) { it + 1 }.first { !File(folder, "$it.html").exists() }
        val page = File(folder, "$name.html")
        val part = File(folder, "$name.part")
        try {
            page.writeText(html)
            part.writeText(JSONObject().put("title", title).put("url", url).toString())
            if (!part.renameTo(File(folder, "$name.json"))) throw IOException("写不进去")
        } catch (e: IOException) {
            page.delete()
            part.delete()
            throw e
        }
        old.forEach(::delete)
    }

    fun delete(page: Saved) {
        page.file.delete()
        File(folder, page.file.nameWithoutExtension + ".json").delete()
    }
}
