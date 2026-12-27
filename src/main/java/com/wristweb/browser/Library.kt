package com.wristweb.browser

import android.annotation.SuppressLint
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
    /** 网页收进圆里，见 WebFrame.fits */
    var fitCorners by Switch(false)

    /** 有新版时提示 */
    var remindUpdate by Switch(true)
    /** 上次自动检查更新的时间，和已经提示过的版本 */
    var updateChecked: Long
        get() = store.getLong("updateChecked", 0)
        set(value) = store.edit().putLong("updateChecked", value).apply()
    var updateSeen: Long
        get() = store.getLong("updateSeen", 0)
        set(value) = store.edit().putLong("updateSeen", value).apply()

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

    /** 要写盘，不在主线程调用。没写进去时返回 false */
    @SuppressLint("ApplySharedPref")
    fun clearHistory() = store.edit().remove(HISTORY).commit()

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

/** 一个标签页。手表内存小，只有正在看的那个真的开着，其余只留 [state]，切回来时恢复。[private] 的不放进 [Tabs]，关掉就没了 */
internal data class Tab(val id: Long, var url: String, var title: String, var state: String? = null, val private: Boolean = false)

/**
 * 所有标签页，最近看过的在前，最多 [MAX] 个。改动先记在内存里，[save] 时有变化才写文件。
 * 写文件在 [disk] 里依次进行，所以后写的总是新的；写不进去时 [onError] 收到原因，原来的文件不动，下次 [save] 再试。
 * 创建时要读文件，不要放在主线程；之后都在同一个线程使用。
 */
internal class Tabs(private val file: File, private val disk: Executor, private val onError: (Throwable) -> Unit) {
    @Volatile private var changed = false
    private val tabs = mutableListOf<Tab>()
    private val recent = mutableListOf<Tab>()

    init {
        runCatching {
            val text = file.readText()
            // 1.2 以前只有标签页，没有最近关闭的
            val root = if (text.startsWith("[")) JSONObject().put("tabs", JSONArray(text)) else JSONObject(text)
            tabs += read(root, "tabs")
            recent += read(root, "closed")
        }
        // 以前的版本会存下超过上限的标签页
        if (trim().isNotEmpty()) changed = true
    }

    private fun read(root: JSONObject, key: String) = root.optJSONArray(key)?.objects().orEmpty()
        .map { Tab(it.getLong("id"), it.getString("url"), it.getString("title"), it.optString("state").ifEmpty { null }) }

    val all: List<Tab> get() = tabs

    /** 最近关掉的，最后关的在前。退出浏览器以后只剩网址，不能回到原来的位置 */
    val closed: List<Tab> get() = recent

    fun find(id: Long) = tabs.find { it.id == id }

    /** 同一个网址已经开着就用原来的。超过上限时关掉最久没看的，交给 [onEvicted] */
    fun open(url: String, onEvicted: (Tab) -> Unit = {}) = tabs.find { it.url == url } ?: add(Tab(newId(), url, ""), onEvicted)

    fun restore(tab: Tab, onEvicted: (Tab) -> Unit = {}): Tab {
        recent.removeAll { it === tab }
        changed = true
        return tabs.find { it.url == tab.url } ?: add(tab.copy(id = newId()), onEvicted)
    }

    private fun add(tab: Tab, onEvicted: (Tab) -> Unit) = tab.also {
        tabs.add(0, it)
        trim().forEach(onEvicted)
        changed = true
    }

    private fun newId() = maxOf(System.currentTimeMillis(), (tabs.maxOfOrNull { it.id } ?: 0) + 1)

    private fun trim(): List<Tab> {
        val extra = tabs.drop(MAX)
        repeat(extra.size) { tabs.removeAt(tabs.lastIndex) }
        extra.asReversed().forEach(::remember)
        return extra
    }

    private fun remember(tab: Tab) {
        recent.removeAll { it.url == tab.url }
        recent.add(0, tab)
        while (recent.size > MAX) recent.removeAt(recent.lastIndex)
    }

    fun touch(tab: Tab) {
        if (tabs.firstOrNull() === tab || tabs.none { it === tab }) return
        tabs.removeAll { it === tab }
        tabs.add(0, tab)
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
        if (tabs.removeAll { it === tab }) {
            remember(tab)
            changed = true
        }
        save()
    }

    /** 最近关闭的也一起清掉。写完文件后 [onDone] 收到结果，null 是成功 */
    fun clear(onDone: (Throwable?) -> Unit) {
        tabs.clear()
        recent.clear()
        // 上一次可能没写成，所以不管有没有变化都要写
        changed = true
        save(onDone)
    }

    fun save() = save(null)

    private fun save(onDone: ((Throwable?) -> Unit)?) {
        if (!changed) return
        changed = false
        val copy = tabs.map { it.copy() }
        val closed = recent.map { it.copy(state = null) }
        disk.execute {
            val error = runCatching { write(copy, closed) }.exceptionOrNull()
            if (error != null) changed = true
            if (onDone != null) onDone(error) else error?.let(onError)
        }
    }

    private fun write(tabs: List<Tab>, closed: List<Tab>) {
        fun array(all: List<Tab>) = JSONArray(
            all.map {
                // 有的网站往历史记录里塞很多数据，太大就只留网址
                JSONObject().put("id", it.id).put("url", it.url).put("title", it.title).put("state", it.state?.takeIf { s -> s.length < 200_000 })
            },
        )
        val part = File(file.path + ".part")
        part.writeText(JSONObject().put("tabs", array(tabs)).put("closed", array(closed)).toString())
        if (!part.renameTo(file)) throw IOException("${file.name} 换不成新的")
    }

    companion object {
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

    /** 清掉写到一半就退出时留下的文件。列表里看不到它们，用户删不了。要和 [save] 在同一个队列里 */
    fun cleanUp() {
        val files = folder.listFiles().orEmpty()
        val listed = files.filter { it.extension == "json" }.map { it.nameWithoutExtension }.toSet()
        files.filter { it.isFile && (it.extension == "part" || it.extension == "html" && it.nameWithoutExtension !in listed) }.forEach { it.delete() }
    }

    fun delete(page: Saved) {
        page.file.delete()
        File(folder, page.file.nameWithoutExtension + ".json").delete()
    }
}
