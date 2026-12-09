@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.dataproxy.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayWatchdogTest {

    private val connected = GatewayStatus.Connected("7", 2)

    @Test
    fun `fires after 3 minutes down and not before, then again 3 minutes later`() = runTest {
        val status = MutableStateFlow<GatewayStatus>(GatewayStatus.WaitingForWifi)
        val fired = mutableListOf<Long>()
        backgroundScope.launch {
            GatewayWatchdog(status, recover = { fired += currentTime }).run()
        }
        runCurrent()

        advanceTimeBy(179_999)
        runCurrent()
        assertTrue("fired early: $fired", fired.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(180_000L), fired)

        advanceTimeBy(179_999)
        runCurrent()
        assertEquals(listOf(180_000L), fired)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(180_000L, 360_000L), fired)
    }

    @Test
    fun `a slow recovery delays the next one, it does not overlap`() = runTest {
        val status = MutableStateFlow<GatewayStatus>(GatewayStatus.WaitingForWifi)
        val fired = mutableListOf<Long>()
        backgroundScope.launch {
            GatewayWatchdog(status, recover = {
                fired += currentTime
                kotlinx.coroutines.delay(60_000L)
            }).run()
        }
        advanceTimeBy(180_000 + 60_000 + 179_999)
        runCurrent()
        assertEquals(listOf(180_000L), fired)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(180_000L, 420_000L), fired)
    }

    @Test
    fun `a connected link never fires, and the count restarts from the moment it drops`() = runTest {
        val status = MutableStateFlow<GatewayStatus>(connected)
        val fired = mutableListOf<Long>()
        backgroundScope.launch {
            GatewayWatchdog(status, recover = { fired += currentTime }).run()
        }
        advanceTimeBy(1_000_000)
        runCurrent()
        assertTrue(fired.isEmpty())

        // Drops at t = 1_000_000: fires 3 minutes later, not before.
        status.value = GatewayStatus.Reconnecting("gateway closed the control connection")
        advanceTimeBy(179_999)
        runCurrent()
        assertTrue(fired.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(1_180_000L), fired)
    }

    @Test
    fun `coming back inside the window cancels the pending fire`() = runTest {
        val status = MutableStateFlow<GatewayStatus>(GatewayStatus.WaitingForWifi)
        val fired = mutableListOf<Long>()
        backgroundScope.launch {
            GatewayWatchdog(status, recover = { fired += currentTime }).run()
        }
        advanceTimeBy(170_000)
        status.value = connected
        runCurrent()
        advanceTimeBy(100_000)
        status.value = GatewayStatus.WaitingForWifi // down again at 270 s
        runCurrent()
        advanceTimeBy(179_999)
        runCurrent()
        assertTrue("fired: $fired", fired.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(450_000L), fired)
    }
}
