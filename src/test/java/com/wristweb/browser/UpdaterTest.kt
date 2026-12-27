package com.wristweb.browser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.random.Random

class UpdaterTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val data = Random(1).nextBytes(500_000)
    private val part get() = File(folder.root, "a.part")
    private var requests = 0

    private fun fetch(size: Int = data.size, open: (Int) -> Updater.Piece) =
        Updater.fetchAll(part, size.toLong(), {}, pause = 0) {
            check(++requests < 100) { "停不下来" }
            open(it.toInt())
        }

    private fun piece(start: Int, length: Int) =
        Updater.Piece(start.toLong(), data.inputStream(start, minOf(length, data.size - start)))

    @Test
    fun resumesWhileThereIsProgress() {
        fetch { from -> piece(from, 70_000) }
        assertArrayEquals(data, part.readBytes())
        assertEquals(8, requests)
    }

    @Test
    fun givesUpOnRepeatedShortAnswers() {
        assertThrows(IOException::class.java) { fetch { piece(0, 2) } }
        assertEquals(4, requests)
        assertEquals(2, part.length())
    }

    @Test
    fun givesUpWhenServerAlwaysStartsOver() {
        assertThrows(IOException::class.java) { fetch { piece(0, 200_000) } }
        assertEquals(5, requests)
    }

    @Test
    fun givesUpOnEmptyAnswers() {
        assertThrows(IOException::class.java) { fetch { piece(it, 0) } }
        assertEquals(4, requests)
    }

    @Test
    fun startsOverAfterAWrongOffset() {
        part.writeBytes(data.copyOf(1000))
        fetch { from -> if (from > 0) piece(from + 5, 100) else piece(0, data.size) }
        assertArrayEquals(data, part.readBytes())
    }

    @Test
    fun stopsWhenThereIsTooMuch() {
        assertThrows(Updater.TooLong::class.java) { fetch(size = 1000) { piece(0, data.size) } }
        assertEquals(1, requests)
        assertFalse(part.exists())
    }

    /** GitHub 下到一半连不上了：换备用地址，从断开的地方接着下 */
    @Test
    fun continuesFromBackup() {
        val starts = mutableListOf<Int>()
        Updater.firstWorking(listOf("github", "backup")) { url ->
            fetch { from ->
                when {
                    url == "backup" -> piece(from, data.size).also { starts += from }
                    from == 0 -> piece(0, 200_000)
                    else -> throw IOException("连不上")
                }
            }
        }
        assertArrayEquals(data, part.readBytes())
        assertEquals(listOf(200_000), starts)
    }

    /** GitHub 正常时不能去碰备用地址，两个都不行时说最后一个的原因 */
    @Test
    fun backupIsOnlyForFailures() {
        val tried = mutableListOf<String>()
        assertEquals(1, Updater.firstWorking(listOf("a", "b")) { tried += it; 1 })
        assertEquals(listOf("a"), tried)
        val error = assertThrows(IOException::class.java) { Updater.firstWorking(listOf("a", "b")) { throw IOException(it) } }
        assertEquals("b", error.message)
    }

    @Test
    fun githubComesFirst() {
        val release = Updater.parse(manifest("ab".repeat(32), 100), listOf("arm64-v8a"))
        assertEquals("https://github.com/lanmuv/watch-web/releases/download/v1.3/a.apk", Updater.apkUrls(release)[0])
        assertEquals("https://github.com/lanmuv/watch-web/releases/latest/download/web.json", Updater.manifestUrls()[0])
    }

    private fun manifest(sha256: String, size: Long) =
        """{"versionCode":4,"versionName":"1.3","files":{"arm64-v8a":{"apk":"a.apk","sha256":"$sha256","size":$size}}}"""

    @Test
    fun manifestIsChecked() {
        val sha256 = "ab".repeat(32)
        assertEquals(sha256, Updater.parse(manifest(sha256.uppercase(), 100), listOf("arm64-v8a")).sha256)
        for ((hash, size) in listOf("" to 100L, "../a" to 100L, sha256 to 0L, sha256 to -1L, sha256 to (1L shl 40)))
            assertThrows(IllegalArgumentException::class.java) { Updater.parse(manifest(hash, size), listOf("arm64-v8a")) }
        assertThrows(IOException::class.java) { Updater.parse(manifest(sha256, 100), listOf("x86")) }
    }

    @Test
    fun saysHowMuchSpaceIsMissing() {
        val mb = 1L shl 20
        assertEquals(null, Updater.shortage(90 * mb, 0, 360 * mb))
        assertEquals("手表空间不够，还差 60.0 MB", Updater.shortage(90 * mb, 0, 300 * mb))
        assertEquals(null, Updater.shortage(90 * mb, 60 * mb, 300 * mb))
    }

    @Test
    fun readsWhereThePieceStarts() {
        assertEquals(100L, Updater.rangeStart("bytes 100-199/500"))
        assertTrue(Updater.rangeStart("bytes */500") == null && Updater.rangeStart(null) == null)
    }
}
