package com.wristweb.browser

import java.net.URLEncoder

internal object Address {
    private val WEB = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)
    private val DOMAIN = Regex("^[^\\s/?#:@]+\\.[^\\s/?#:@.\\d][^\\s/?#:@.]*(:\\d+)?([/?#]\\S*)?$")
    /** 局域网设备大多没有证书，用 http */
    private val LOCAL = Regex("^(localhost|\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:]+])(:\\d+)?([/?#]\\S*)?$")

    fun isWeb(url: String) = WEB.matches(url)

    /** 输入的是网址就打开，否则当搜索词 */
    fun of(input: String): String {
        // 中文输入法容易打出全角标点
        val text = input.trim().replace('。', '.').replace('：', ':')
        return when {
            isWeb(text) -> text
            LOCAL.matches(text) -> "http://$text"
            DOMAIN.matches(text) -> "https://$text"
            else -> "https://cn.bing.com/search?q=" + URLEncoder.encode(input.trim(), "UTF-8")
        }
    }

    fun host(url: String) = url.substringAfter("://").substringBefore('/').substringBefore('?').removePrefix("www.")
}
