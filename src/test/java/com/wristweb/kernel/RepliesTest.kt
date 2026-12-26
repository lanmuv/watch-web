package com.wristweb.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RepliesTest {
    private val timers = mutableListOf<Runnable>()
    private val got = mutableListOf<String>()
    private val replies = Replies<String>(10, { task, _ -> timers += task }, { timers -= it })

    @Test
    fun everyQuestionIsAnsweredOnce() {
        val first = replies.add("超时") { got += "1$it" }
        val second = replies.add("超时") { got += "2$it" }
        replies.answer(second, "好")
        timers.toList().forEach { it.run() }
        // 迟到的、重复的都不算
        replies.answer(first, "好")
        replies.answer(second, "好")
        assertEquals(listOf("2好", "1超时"), got)
        assertTrue(timers.isEmpty())
    }

    @Test
    fun disconnectingFailsAllAndAllowsNewQuestions() {
        replies.add("超时") {
            got += it
            replies.add("超时") { again -> got += again }
        }
        replies.failAll("断开")
        assertEquals(listOf("断开"), got)
        replies.answer(2, "好")
        assertEquals(listOf("断开", "好"), got)
    }

    @Test
    fun clearedQuestionsStaySilent() {
        replies.add("超时") { got += it }
        replies.clear()
        assertTrue(timers.isEmpty() && got.isEmpty())
    }

    @Test
    fun zeroMeansNoDeadline() {
        replies.add("超时", timeout = 0) { got += it }
        assertTrue(timers.isEmpty())
    }
}
