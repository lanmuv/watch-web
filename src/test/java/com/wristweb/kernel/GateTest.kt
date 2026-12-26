package com.wristweb.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GateTest {
    private val timers = mutableListOf<Runnable>()
    private val got = mutableListOf<String>()
    private val gate = Gate("太久", Replies(10, { task, _ -> timers += task }, { timers -= it }))

    private fun wait(name: String) = gate.pass({ got += "$name$it" }) { got += "${name}好" }

    @Test
    fun letsEveryoneThroughOnceItOpens() {
        wait("a")
        wait("b")
        gate.open()
        wait("c")
        assertEquals(listOf("a好", "b好", "c好"), got.sorted())
        assertTrue(timers.isEmpty())
    }

    @Test
    fun failureReachesThoseWaitingAndLaterOnesMayStillPass() {
        wait("a")
        gate.fail("装不上")
        wait("b")
        gate.open()
        assertEquals(listOf("a装不上", "b好"), got)
    }

    @Test
    fun lateOpeningDoesNotWakeThoseWhoGaveUp() {
        wait("a")
        timers.toList().forEach { it.run() }
        gate.open()
        assertEquals(listOf("a太久"), got)
    }

    @Test
    fun disconnectingMakesNewcomersWait() {
        gate.open()
        gate.close()
        wait("a")
        assertTrue(got.isEmpty())
        gate.open()
        assertEquals(listOf("a好"), got)
    }
}
