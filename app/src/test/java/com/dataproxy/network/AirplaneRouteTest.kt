package com.dataproxy.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AirplaneRouteTest {

    private class Fake {
        var assistantProblem: String? = null
        var shizukuProblem: String? = null
        var assistantFails: Exception? = null
        var shizukuFails: Exception? = null
        val used = mutableListOf<String>()

        val route = AirplaneRoute(
            assistantProblem = { assistantProblem },
            assistant = { on -> used += "assistant $on"; assistantFails?.let { throw it } },
            shizukuProblem = { shizukuProblem },
            shizuku = { on -> used += "shizuku $on"; shizukuFails?.let { throw it } },
        )
    }

    private val noAssistant = "DataProxy is not the assistant app"

    private suspend fun failureOf(route: AirplaneRoute): String? = try {
        route.set(true)
        null
    } catch (e: IllegalStateException) {
        e.message
    }

    @Test
    fun `the assistant alone is enough`() = runTest {
        val fake = Fake().apply { shizukuProblem = "Shizuku is not running" }

        fake.route.set(true)

        assertNull(fake.route.blocker())
        assertEquals(listOf("assistant true"), fake.used)
    }

    @Test
    fun `the assistant goes first when both are there`() = runTest {
        val fake = Fake()

        fake.route.set(false)

        assertEquals(listOf("assistant false"), fake.used)
    }

    @Test
    fun `Shizuku takes over when DataProxy is not the assistant`() = runTest {
        val fake = Fake().apply { assistantProblem = noAssistant }

        fake.route.set(true)

        assertNull(fake.route.blocker())
        assertEquals(listOf("shizuku true"), fake.used)
    }

    @Test
    fun `Shizuku takes over when the assistant's step fails`() = runTest {
        val fake = Fake().apply { assistantFails = IllegalStateException("still reads off") }

        fake.route.set(true)

        assertEquals(listOf("assistant true", "shizuku true"), fake.used)
    }

    @Test
    fun `with neither, the blocker and the failure name both reasons`() = runTest {
        val fake = Fake().apply {
            assistantProblem = noAssistant
            shizukuProblem = "Shizuku is not running"
        }

        val both = "DataProxy is not the assistant app and Shizuku is not running"
        assertEquals(both, fake.route.blocker())
        assertEquals(both, failureOf(fake.route))
        assertEquals(emptyList<String>(), fake.used)
    }

    @Test
    fun `Shizuku running without permission is worded as such`() = runTest {
        val fake = Fake().apply {
            assistantProblem = noAssistant
            shizukuProblem = "Shizuku has not allowed it"
        }

        assertEquals("DataProxy is not the assistant app and Shizuku has not allowed it", fake.route.blocker())
    }

    @Test
    fun `a failed assistant step and no Shizuku names both`() = runTest {
        val fake = Fake().apply {
            assistantFails = IllegalStateException("still reads off")
            shizukuProblem = "Shizuku is not running"
        }

        assertEquals(
            "the assistant app could not switch it: still reads off and Shizuku is not running",
            failureOf(fake.route),
        )
    }

    @Test
    fun `both failing names both`() = runTest {
        val fake = Fake().apply {
            assistantFails = IllegalStateException("still reads off")
            shizukuFails = IllegalStateException("cmd connectivity airplane-mode enable exited 1")
        }

        assertEquals(
            "the assistant app could not switch it: still reads off and Shizuku failed: " +
                "cmd connectivity airplane-mode enable exited 1",
            failureOf(fake.route),
        )
    }

    @Test
    fun `a cancelled assistant step does not fall back`() = runTest {
        val fake = Fake().apply { assistantFails = CancellationException("stopped") }

        var cancelled = false
        try {
            fake.route.set(true)
        } catch (e: CancellationException) {
            cancelled = true
        }

        assertEquals(true, cancelled)
        assertEquals(listOf("assistant true"), fake.used)
    }
}
