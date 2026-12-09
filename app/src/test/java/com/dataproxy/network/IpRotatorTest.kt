package com.dataproxy.network

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class IpRotatorTest {

    private fun rotator(
        ips: List<String?>,
        reconnects: List<Boolean> = List(10) { true },
        blocker: String? = null,
    ): Pair<IpRotator, () -> Int> {
        val ipQueue = ArrayDeque(ips)
        val reconnectQueue = ArrayDeque(reconnects)
        var reconnectCalls = 0
        val r = IpRotator(
            blocker = { blocker },
            currentIp = { ipQueue.removeFirst() },
            reconnect = { reconnectCalls++; reconnectQueue.removeFirst() },
            clock = { 0L },
        )
        return r to { reconnectCalls }
    }

    @Test
    fun `new IP on the first reconnect`() = runTest {
        val (r, calls) = rotator(listOf("1.1.1.1", "2.2.2.2"))
        assertEquals(IpRotator.Result.Rotated("1.1.1.1", "2.2.2.2", 1, 0L), r.rotate())
        assertEquals(1, calls())
    }

    @Test
    fun `retries while the carrier hands back the same IP`() = runTest {
        val (r, calls) = rotator(listOf("1.1.1.1", "1.1.1.1", "3.3.3.3"))
        assertEquals(IpRotator.Result.Rotated("1.1.1.1", "3.3.3.3", 2, 0L), r.rotate())
        assertEquals(2, calls())
    }

    @Test
    fun `gives up after three unchanged attempts`() = runTest {
        val (r, calls) = rotator(List(4) { "1.1.1.1" })
        assertEquals(IpRotator.Result.Unchanged("1.1.1.1", 3, 0L), r.rotate())
        assertEquals(3, calls())
    }

    @Test
    fun `refuses while Shizuku is not ready`() = runTest {
        val (r, calls) = rotator(listOf("1.1.1.1"), blocker = "Shizuku is not running")
        assertEquals(IpRotator.Result.NotReady("Shizuku is not running"), r.rotate())
        assertEquals(0, calls())
    }

    @Test
    fun `no mobile data before or after`() = runTest {
        assertEquals(IpRotator.Result.NoMobileData, rotator(listOf(null)).first.rotate())
        assertEquals(IpRotator.Result.NoMobileData, rotator(listOf("1.1.1.1"), reconnects = listOf(false)).first.rotate())
        assertEquals(IpRotator.Result.NoMobileData, rotator(listOf("1.1.1.1", null)).first.rotate())
    }

    @Test
    fun `a failed reconnect that left airplane mode on is reported as stuck, not as no mobile data`() = runTest {
        val r = IpRotator(
            blocker = { null },
            currentIp = { "1.1.1.1" },
            reconnect = { false },
            clock = { 0L },
            airplaneStuck = { "Shizuku is not running" },
        )
        val result = r.rotate()
        assertEquals(IpRotator.Result.AirplaneStuck("Shizuku is not running"), result)
        assertEquals(
            RotationReport(7, error = "airplane mode stuck on: Shizuku is not running"),
            RotationReport.of(7, result),
        )
    }
}
