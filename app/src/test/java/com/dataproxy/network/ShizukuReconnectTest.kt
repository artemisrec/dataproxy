@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.dataproxy.network

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuReconnectTest {

    @Test
    fun `asks at once and every 30 s while there is no connection`() = runTest {
        val asked = mutableListOf<Long>()
        backgroundScope.launch {
            ShizukuReconnect(connected = { false }, request = { asked += currentTime }).run()
        }
        advanceTimeBy(60_001)
        runCurrent()

        assertEquals(listOf(0L, 30_000L, 60_000L), asked)
    }

    @Test
    fun `stops asking once connected and asks again when the binder dies`() = runTest {
        var connected = false
        val asked = mutableListOf<Long>()
        val seen = mutableListOf<Long>()
        backgroundScope.launch {
            ShizukuReconnect(
                connected = { connected },
                request = { asked += currentTime },
                onConnected = { seen += currentTime },
            ).run()
        }
        runCurrent()
        connected = true
        advanceTimeBy(90_001)
        runCurrent()
        assertEquals(listOf(0L), asked)
        assertEquals(listOf(30_000L, 60_000L, 90_000L), seen)

        connected = false
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(listOf(0L, 120_000L), asked)
    }

    @Test
    fun `cancelling it ends the asking`() = runTest {
        var asked = 0
        val job = launch { ShizukuReconnect(connected = { false }, request = { asked++ }).run() }
        runCurrent()
        job.cancel()
        advanceTimeBy(300_000)
        runCurrent()

        assertEquals(1, asked)
        assertTrue(job.isCancelled)
    }

    // --------------------------------------------------------------- the reply

    private fun reply(
        code: Int = REPLY_CODE,
        callingUid: Int = 10_123,
        shizukuUid: Int? = 10_123,
        binder: String? = "binder",
    ): Triple<Boolean, Int, List<String>> {
        var reads = 0
        val delivered = mutableListOf<String>()
        val handled = handleBinderReply(
            code, callingUid, shizukuUid,
            read = { reads++; binder },
            deliver = { delivered += it },
        )
        return Triple(handled, reads, delivered)
    }

    @Test
    fun `the Shizuku app's binder is taken`() {
        assertEquals(Triple(true, 1, listOf("binder")), reply())
    }

    @Test
    fun `a reply from another uid is not even read`() {
        assertEquals(Triple(false, 0, emptyList<String>()), reply(callingUid = 10_999))
        // Shell and root are not the Shizuku app either.
        assertEquals(Triple(false, 0, emptyList<String>()), reply(callingUid = 2_000))
        assertEquals(Triple(false, 0, emptyList<String>()), reply(shizukuUid = null))
    }

    @Test
    fun `another transaction code is left alone`() {
        assertEquals(Triple(false, 0, emptyList<String>()), reply(code = 2))
    }

    @Test
    fun `a null binder means the server is not up`() {
        val (handled, reads, delivered) = reply(binder = null)

        assertTrue(handled)
        assertEquals(1, reads)
        assertFalse(delivered.isNotEmpty())
    }
}
