package com.wristweb.browser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class Bookmark(val url: String, val title: String)

/** 收藏、历史和字号，存在本机 */
internal class Library(context: Context) {

    private val store = context.getSharedPreferences("browser", Context.MODE_PRIVATE)

    val favorites get() = read(FAVORITES)
    val history get() = read(HISTORY)

    var fontScale: Float
        get() = store.getFloat(FONT, 1f)
        set(value) = store.edit().putFloat(FONT, value).apply()

    fun isFavorite(url: String) = favorites.any { it.url == url }

    fun toggleFavorite(page: Bookmark) {
        val others = favorites.filter { it.url != page.url }
        write(FAVORITES, if (others.size == favorites.size) listOf(page) + others else others)
    }

    fun visit(page: Bookmark) = write(HISTORY, (listOf(page) + history.filter { it.url != page.url }).take(MAX_HISTORY))

    fun clearHistory() = write(HISTORY, emptyList())

    private fun read(key: String): List<Bookmark> {
        val array = JSONArray(store.getString(key, "[]"))
        return List(array.length()) { array.getJSONObject(it) }.map { Bookmark(it.getString("url"), it.getString("title")) }
    }

    private fun write(key: String, pages: List<Bookmark>) {
        val array = JSONArray(pages.map { JSONObject().put("url", it.url).put("title", it.title) })
        store.edit().putString(key, array.toString()).apply()
    }

    private companion object {
        const val FAVORITES = "favorites"
        const val HISTORY = "history"
        const val FONT = "fontScale"
        const val MAX_HISTORY = 60
    }
}
