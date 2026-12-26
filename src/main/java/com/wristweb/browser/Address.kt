package com.wristweb.browser

import java.net.URLEncoder

internal class SearchEngine(val name: String, val prefix: String)

internal object Address {
    val ENGINES = listOf(
        SearchEngine("必应", "https://cn.bing.com/search?q="),
        SearchEngine("百度", "https://m.baidu.com/s?word="),
        SearchEngine("搜狗", "https://m.sogou.com/web/searchList.jsp?keyword="),
        SearchEngine("360 搜索", "https://m.so.com/s?q="),
        SearchEngine("谷歌", "https://www.google.com/search?q="),
        SearchEngine("DuckDuckGo", "https://duckduckgo.com/?q="),
    )

    private val WEB = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)
    private val DOMAIN = Regex("^[^\\s/?#:@]+\\.[^\\s/?#:@.\\d][^\\s/?#:@.]*(:\\d+)?([/?#]\\S*)?$")
    /** 局域网设备大多没有证书，用 http */
    private val LOCAL = Regex("^(localhost|\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:]+])(:\\d+)?([/?#]\\S*)?$")

    fun isWeb(url: String) = WEB.matches(url)

    /** 输入的是网址就打开，否则当搜索词 */
    fun of(input: String, engine: SearchEngine = ENGINES[0]): String {
        // 中文输入法容易打出全角标点
        val text = input.trim().replace('。', '.').replace('：', ':')
        return when {
            isWeb(text) -> text
            LOCAL.matches(text) -> "http://$text"
            DOMAIN.matches(text) -> "https://$text"
            else -> engine.prefix + URLEncoder.encode(input.trim(), "UTF-8")
        }
    }

    fun host(url: String) = url.substringAfter("://").substringBefore('/').substringBefore('?').removePrefix("www.")
}
