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
