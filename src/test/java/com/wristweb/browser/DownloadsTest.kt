package com.wristweb.browser

import com.wristweb.Uploads
import com.wristweb.Voice
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream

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

    private class Flaky(private val data: ByteArray, private val breakAt: Int) : InputStream() {
        private var at = 0
        override fun read(): Int {
            if (at == breakAt) throw IOException("断了")
            return if (at < data.size) data[at++].toInt() and 0xff else -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at == breakAt) throw IOException("断了")
            val n = minOf(len, (if (breakAt < 0) data.size else minOf(breakAt, data.size)) - at)
            if (n <= 0) return -1
            data.copyInto(b, off, at, at + n)
            at += n
            return n
        }
    }

    @Test
    fun brokenDownloadContinuesWhereItStopped() {
        val data = ByteArray(200_000) { (it * 7).toByte() }
        val part = File(folder.root, "a")
        val asked = mutableListOf<Long>()
        Downloads.receive(Downloads.Job("a", data.size.toLong()), part, Flaky(data, 70_000), pause = 0) { from ->
            asked += from
            // 第一次重连失败，第二次又断一次
            when (asked.size) {
                1 -> throw IOException("连不上")
                2 -> Flaky(data.copyOfRange(from.toInt(), data.size), 50_000)
                else -> Flaky(data.copyOfRange(from.toInt(), data.size), -1)
            }
        }
        assertArrayEquals(data, part.readBytes())
        assertEquals(listOf(70_000L, 70_000L, 120_000L), asked)
    }

    @Test
    fun stopsWhenItCannotContinue() {
        val data = ByteArray(1000)
        fun job() = Downloads.Job("a", 1000)
        val part = File(folder.root, "a")
        assertThrows(IOException::class.java) { Downloads.receive(job(), part, Flaky(data, 500), pause = 0, resume = null) }
        var tries = 0
        assertThrows(Downloads.Changed::class.java) { Downloads.receive(job(), part, Flaky(data, 500), pause = 0) { tries++; throw Downloads.Changed() } }
        assertEquals(1, tries)
        assertThrows(IOException::class.java) { Downloads.receive(job(), part, Flaky(data, 500), pause = 0) { tries++; throw IOException() } }
        assertEquals(6, tries)
        // 用户取消了就不再重连
        val cancelled = job().apply { this.cancelled = true }
        assertThrows(IOException::class.java) { Downloads.receive(cancelled, part, Flaky(data, 500), pause = 0) { tries++; throw IOException() } }
        assertEquals(6, tries)
    }

    @Test
    fun onlyContinuesTheSameFile() {
        val ok = mapOf("Accept-Ranges" to "bytes", "ETag" to "\"x\"")
        assertEquals("\"x\"", Downloads.validator("https://a.com/x", ok, 10))
        assertEquals("Mon", Downloads.validator("https://a.com/x", mapOf("accept-ranges" to "bytes", "etag" to "W/\"x\"", "last-modified" to "Mon"), 10))
        assertNull(Downloads.validator("https://a.com/x", ok - "ETag", 10))
        assertNull(Downloads.validator("https://a.com/x", ok - "Accept-Ranges", 10))
        assertNull(Downloads.validator("https://a.com/x", ok, -1))
        assertNull(Downloads.validator("blob:https://a.com/x", ok, 10))
    }

    @Test
    fun uploadTypes() {
        assertTrue(Uploads.accepts(emptyList(), "a.zip", "application/zip"))
        assertTrue(Uploads.accepts(listOf("image/*"), "a.png", "image/png"))
        assertTrue(Uploads.accepts(listOf("application/pdf", ".EPUB"), "a.epub", "application/epub+zip"))
        assertFalse(Uploads.accepts(listOf("image/*", ".pdf"), "a.txt", "text/plain"))
        assertEquals("b_.txt", Uploads.safeName("../a/b?.txt"))
        assertEquals("file", Uploads.safeName(".."))
    }

    @Test
    fun voiceResultWithoutPunctuation() = assertEquals("今天天气", Voice.clean(" 今天天气。"))

    @Test
    fun checksForUpdatesOncePerDay() {
        val day = 86_400_000L
        assertTrue(Updater.dueForCheck(0, 9 * day))
        assertFalse(Updater.dueForCheck(9 * day, 9 * day + 5))
        assertTrue(Updater.dueForCheck(10 * day, 9 * day))
    }
}
