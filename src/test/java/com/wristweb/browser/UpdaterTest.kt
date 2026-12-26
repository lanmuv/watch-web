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

    @Test
    fun readsWhereThePieceStarts() {
        assertEquals(100L, Updater.rangeStart("bytes 100-199/500"))
        assertTrue(Updater.rangeStart("bytes */500") == null && Updater.rangeStart(null) == null)
    }
}
