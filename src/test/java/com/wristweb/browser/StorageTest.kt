package com.wristweb.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** 存储写满或者写不进去时，原来的数据要还在 */
class StorageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, "tabs.json")
    private val errors = mutableListOf<Throwable>()
    private var writes = 0
    private fun tabs() = Tabs(file, { writes++; it.run() }, errors::add)

    /** 让写入失败：要写的文件名被一个文件夹占着 */
    private fun block(name: String) = File(folder.root, name).apply { mkdirs() }

    @Test
    fun tabsAreWrittenOnlyWhenChanged() {
        val tabs = tabs()
        tabs.save()
        assertEquals(0, writes)
        val tab = tabs.open("https://a.com")
        tabs.touch(tab)
        tabs.update(tab, "https://a.com", "A", "state")
        tabs.save()
        tabs.save()
        tabs.update(tab, "https://a.com", "A", "state")
        tabs.touch(tab)
        tabs.save()
        assertEquals(1, writes)
        assertEquals("state", tabs().all.single().state)
    }

    @Test
    fun lastChangeWins() {
        val waiting = mutableListOf<Runnable>()
        val tabs = Tabs(file, waiting::add, errors::add)
        val tab = tabs.open("https://a.com")
        for (i in 1..3) {
            tabs.update(tab, "https://a.com/$i", "", null)
            tabs.save()
        }
        waiting.forEach { it.run() }
        assertEquals("https://a.com/3", tabs().all.single().url)
    }

    @Test
    fun failedSaveKeepsTheOldFileAndIsRetried() {
        val tabs = tabs()
        tabs.open("https://old.com")
        tabs.save()
        val blocker = block("tabs.json.part")
        tabs.open("https://new.com")
        tabs.save()
        assertEquals(1, errors.size)
        assertEquals(listOf("https://old.com"), tabs().all.map { it.url })
        blocker.delete()
        tabs.save()
        assertEquals(listOf("https://new.com", "https://old.com"), tabs().all.map { it.url })
    }

    @Test
    fun ninthTabPushesOutTheOldest() {
        val tabs = tabs()
        val evicted = mutableListOf<Tab>()
        for (i in 1..Tabs.MAX) tabs.open("https://a.com/$i", evicted::add)
        // 已经开着的再打开一次，不能挤掉别的
        tabs.touch(tabs.open("https://a.com/1", evicted::add))
        assertTrue(evicted.isEmpty())
        tabs.open("https://a.com/9", evicted::add)
        assertEquals(listOf("https://a.com/2"), evicted.map { it.url })
        assertEquals(Tabs.MAX, tabs.all.size)
        assertEquals(listOf("https://a.com/9", "https://a.com/1", "https://a.com/8"), tabs.all.take(3).map { it.url })
        assertEquals(Tabs.MAX, tabs.all.map { it.id }.toSet().size)
    }

    @Test
    fun closedTabComesBack() {
        val tabs = tabs()
        val tab = tabs.open("https://a.com")
        tabs.update(tab, "https://a.com/x", "A", "state")
        tabs.close(tab)
        assertTrue(tabs.all.isEmpty())
        // 重新启动后还能恢复，只是不记得滚动位置
        assertEquals("https://a.com/x" to null, tabs().closed.single().let { it.url to it.state })
        assertEquals("state", tabs.restore(tabs.closed.single()).state)
        assertTrue(tabs.closed.isEmpty())
        assertEquals("https://a.com/x", tabs.all.single().url)
    }

    @Test
    fun readsTheOldFormatAndDropsTheExtra() {
        file.writeText((1..12).joinToString(",", "[", "]") { """{"id":$it,"url":"https://a.com/$it","title":"$it"}""" })
        val tabs = tabs()
        assertEquals((1..8).map { "https://a.com/$it" }, tabs.all.map { it.url })
        assertEquals((9..12).map { "https://a.com/$it" }, tabs.closed.map { it.url })
        tabs.save()
        assertEquals(tabs.all, tabs().all)
    }

    @Test
    fun clearReportsWhetherItReachedTheDisk() {
        val tabs = tabs()
        tabs.close(tabs.open("https://b.com"))
        tabs.open("https://a.com")
        tabs.save()
        val results = mutableListOf<Throwable?>()
        val blocker = block("tabs.json.part")
        tabs.clear(results::add)
        assertTrue(results.single() is IOException)
        blocker.delete()
        tabs.clear(results::add)
        assertEquals(null, results.last())
        val again = tabs()
        assertTrue(again.all.isEmpty() && again.closed.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun leftoversAreRemovedButPagesStay() {
        val root = File(folder.root, "offline")
        val offline = Offline(root)
        offline.save("a", "https://a.com", "x")
        File(root, "1.html").writeText("半份")
        File(root, "2.part").writeText("{")
        offline.cleanUp()
        assertEquals("x", offline.all.single().file.readText())
        assertEquals(2, root.listFiles()!!.size)
    }

    @Test
    fun offlinePageIsReplacedOnlyByACompleteOne() {
        val root = File(folder.root, "offline")
        val offline = Offline(root)
        offline.save("旧", "https://a.com", "old")
        val old = offline.all.single()
        // 接下来几毫秒会用到的名字都占住，索引写不出来
        val now = System.currentTimeMillis()
        val blockers = (now..now + 3000).map { File(root, "$it.part").apply { mkdirs() } }
        assertThrows(IOException::class.java) { offline.save("新", "https://a.com", "new") }
        assertEquals("old", offline.all.single().file.readText())
        assertEquals(old.file, offline.all.single().file)
        assertEquals(1, root.listFiles { f -> f.extension == "html" }!!.size)
        blockers.forEach { it.delete() }
        offline.save("新", "https://a.com", "new")
        assertEquals("new", offline.all.single().file.readText())
    }

    @Test
    fun offlinePageWithoutContentIsNotListed() {
        val offline = Offline(File(folder.root, "offline"))
        offline.save("a", "https://a.com", "x")
        offline.all.single().file.delete()
        assertTrue(offline.all.isEmpty())
    }
}
