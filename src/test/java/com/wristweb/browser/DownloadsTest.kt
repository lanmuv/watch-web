package com.wristweb.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun name(url: String, disposition: String? = null, type: String? = null) =
        Downloads.fileName(url, buildMap { disposition?.let { put("Content-Disposition", it) }; type?.let { put("content-type", it) } })

    @Test
    fun namesFromServerThenAddress() {
        assertEquals("报告 1.pdf", name("https://a.com/x", "attachment; filename=\"a.pdf\"; filename*=UTF-8''%E6%8A%A5%E5%91%8A%201.pdf"))
        assertEquals("a b.zip", name("https://a.com/x", "attachment; filename=\"a b.zip\""))
        assertEquals("c.zip", name("https://a.com/x", "attachment;filename=c.zip; size=3"))
        assertEquals("书.epub", name("https://a.com/d/%E4%B9%A6.epub?t=1#x"))
        assertEquals("a+b.apk", name("https://a.com/a+b.apk"))
        assertEquals("get.png", name("https://a.com/get?id=1", type = "image/png; q=1"))
        assertEquals("下载.pdf", name("https://a.com/", type = "application/pdf"))
        assertEquals("下载", name("https://a.com"))
        assertEquals("下载.png", name("data:image/png;base64,AA/BB.c", type = "image/png"))
    }

    @Test
    fun namesCannotLeaveTheFolder() {
        assertEquals("passwd.txt", name("https://a.com/x", "attachment; filename=\"../../etc/passwd.txt\""))
        assertEquals("b.txt", name("https://a.com/x", "attachment; filename*=UTF-8''..%2F..%5Cb.txt"))
        assertEquals("x.txt", name("https://a.com/%2E%2E%2Fx.txt"))
        assertEquals("下载", name("https://a.com/.."))
    }

    private val manifest = """{"versionCode":2,"versionName":"1.1","notes":"n","files":{"armeabi-v7a":{"apk":"%s","sha256":"${"ab".repeat(32)}","size":9}}}"""

    @Test
    fun updatePicksThisWatchsPackage() {
        val release = Updater.parse(manifest.format("wristweb-1.1-arm32.apk"), listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("wristweb-1.1-arm32.apk", release.apk)
        assertEquals(2L, release.code)
        assertThrows(Exception::class.java) { Updater.parse(manifest.format("a.apk"), listOf("arm64-v8a")) }
        assertThrows(Exception::class.java) { Updater.parse(manifest.format("../a.apk"), listOf("armeabi-v7a")) }
    }

    @Test
    fun anyFileNameSurvivesCleaningUp() {
        val folder = File(folder.root, "Download").apply { mkdirs() }
        File(folder, "notes.part").writeText("a")
        val half = File(this.folder.root, "downloading").apply { mkdirs() }.resolve("half.zip").apply { writeText("b") }
        assertEquals(listOf("notes.part"), Downloads.files(folder).map { it.name })
        Downloads.cleanUp(folder)
        assertEquals(listOf("notes.part"), Downloads.files(folder).map { it.name })
        assertFalse(half.exists())
    }

    @Test
    fun searchEngines() = assertEquals("https://m.baidu.com/s?word=a+b", Address.of("a b", Address.ENGINES[1]))
}
