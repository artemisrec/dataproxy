@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.dataproxy.network

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AirplaneRestorerTest {

    /** A fake airplane switch: [disable] fails the first [failures] times, then really turns it off. */
    private class Fake(var on: Boolean = true, private var failures: Int = 0, private val acceptedButIgnored: Boolean = false) {
        val tryTimes = mutableListOf<Long>()
        val logs = mutableListOf<String>()
        var now: () -> Long = { 0L }

        suspend fun disable() {
            tryTimes += now()
            if (failures > 0) {
                failures--
                throw IllegalStateException("Shizuku is not running; start it in the Shizuku app")
            }
            if (!acceptedButIgnored) on = false
        }
    }

    private fun TestScope.restorer(f: Fake, backoff: List<Long> = AirplaneRestorer.DEFAULT_BACKOFF_MS): AirplaneRestorer {
        f.now = { currentTime }
        return AirplaneRestorer(isOn = { f.on }, disable = f::disable, log = { f.logs += it }, backoffMs = backoff)
    }

    @Test
    fun `off on the first try needs no retry`() = runTest {
        val f = Fake()
        assertEquals(null, restorer(f).ensureOff())
        assertEquals(listOf(0L), f.tryTimes)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a failed off is retried with growing pauses until the setting reads off`() = runTest {
        val f = Fake(failures = 3)
        assertEquals(null, restorer(f).ensureOff())
        // Tries at 0 s, then after 1 s, 2 s and 4 s pauses; the fourth works.
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L), f.tryTimes)
        assertTrue(f.logs.any { it.contains("still on after try 1") && it.contains("Shizuku is not running") })
        assertTrue(f.logs.any { it.contains("off after try 4") })
    }

    @Test
    fun `a command that succeeds but leaves the setting on is retried too`() = runTest {
        val f = Fake(acceptedButIgnored = true)
        // The setting flips after the third command, as a slow settings write would.
        val flipping = AirplaneRestorer(
            isOn = { f.on },
            disable = { f.disable(); if (f.tryTimes.size == 3) f.on = false },
            log = { f.logs += it },
        )
        assertEquals(null, flipping.ensureOff())
        assertEquals(3, f.tryTimes.size)
    }

    @Test
    fun `permanently stuck ends in a failure after about a minute, naming the last error`() = runTest {
        val f = Fake(failures = Int.MAX_VALUE)
        val reason = restorer(f).ensureOff()
        assertEquals("Shizuku is not running; start it in the Shizuku app", reason)
        assertEquals(7, f.tryTimes.size)
        assertEquals(0L, f.tryTimes.first())
        assertEquals(60_000L, f.tryTimes.last())
        assertEquals(60_000L, currentTime)
        assertEquals(
            "airplane mode stuck on: Shizuku is not running; start it in the Shizuku app",
            AirplaneRestorer.stuckMessage(reason!!),
        )
        assertTrue(f.on)
    }

    @Test
    fun `an accepted command that never changes the setting says the setting still reads on`() = runTest {
        val f = Fake(acceptedButIgnored = true)
        assertEquals("the setting still reads on", restorer(f, listOf(10L, 10L)).ensureOff())
        assertEquals(3, f.tryTimes.size)
    }

    @Test
    fun `onlyIfOn does nothing when the setting already reads off`() = runTest {
        val f = Fake(on = false)
        assertEquals(null, restorer(f).ensureOff(onlyIfOn = true))
        assertTrue(f.tryTimes.isEmpty())
    }

    @Test
    fun `an on command that throws after the setting flipped still ends as stuck`() = runTest {
        // Shizuku died with the Wi-Fi right after airplane mode went on.
        val f = Fake(on = true, failures = Int.MAX_VALUE)
        val reason = restorer(f).cycle(4_000L) { throw IllegalStateException("binder died") }
        assertEquals("Shizuku is not running; start it in the Shizuku app", reason)
        assertEquals(7, f.tryTimes.size)
        val r = IpRotator(
            blocker = { null },
            currentIp = { "1.1.1.1" },
            reconnect = { false },
            airplaneStuck = { reason },
        )
        assertTrue(r.rotate() is IpRotator.Result.AirplaneStuck)
    }

    @Test
    fun `an on command that throws with the setting still off is rethrown without commands`() = runTest {
        val f = Fake(on = false)
        try {
            restorer(f).cycle(4_000L) { throw IllegalStateException("binder died") }
            org.junit.Assert.fail("expected the on failure")
        } catch (e: IllegalStateException) {
            assertEquals("binder died", e.message)
        }
        assertTrue(f.tryTimes.isEmpty())
    }

    @Test
    fun `a normal cycle turns it on, waits, and ends off`() = runTest {
        val f = Fake(on = false)
        val r = restorer(f)
        assertEquals(null, r.cycle(4_000L) { on -> f.on = on })
        assertEquals(listOf(4_000L), f.tryTimes)
        assertEquals(false, f.on)
    }
}
