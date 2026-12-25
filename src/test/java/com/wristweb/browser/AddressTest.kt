package com.wristweb.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AddressTest {
    @Test
    fun addressesAndSearches() {
        for ((input, url) in mapOf(
            " example.com " to "https://example.com",
            "Example.com:8443/a?b=1" to "https://Example.com:8443/a?b=1",
            "新华网.中国" to "https://新华网.中国",
            "example。com" to "https://example.com",
            "HTTP://a.com/x" to "HTTP://a.com/x",
            "192.168.1.1" to "http://192.168.1.1",
            "localhost:8080/x" to "http://localhost:8080/x",
            "今天 天气" to "https://cn.bing.com/search?q=%E4%BB%8A%E5%A4%A9+%E5%A4%A9%E6%B0%94",
            "圆周率 3.14" to "https://cn.bing.com/search?q=%E5%9C%86%E5%91%A8%E7%8E%87+3.14",
            "3.14" to "https://cn.bing.com/search?q=3.14",
            "javascript:alert(1)" to "https://cn.bing.com/search?q=javascript%3Aalert%281%29",
            "file:///etc/hosts" to "https://cn.bing.com/search?q=file%3A%2F%2F%2Fetc%2Fhosts",
        )) assertEquals(input, url, Address.of(input))
    }

    @Test
    fun onlyWebAddressesAreAccepted() {
        for (url in listOf("javascript:alert(1)", "file:///sdcard/a", "content://a/b", "about:config", "intent://a", "http://"))
            assertFalse(url, Address.isWeb(url))
    }

    @Test
    fun hostForDisplay() = assertEquals("a.com:8080", Address.host("https://www.a.com:8080/x?y"))
}
