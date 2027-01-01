@file:OptIn(ExperimentalCoroutinesApi::class)

package com.dataproxy.assistant

import com.dataproxy.network.AirplaneRestorer
import com.dataproxy.network.AirplaneRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantSwitchTest {

    /**
     * Android as the switch sees it. A request is acted on [actsAfterMs] after
     * it was sent, requests in the order they were sent.
     */
    private class Phone(private val scope: TestScope) {
        var airplane = false
        var unavailable: String? = null
        /** False: Android never shows the session it was asked for. */
        var delivers = true
        var actsAfterMs = 300L
        /** False: the request is taken and nothing happens. */
        var applies = true
        var refusal: String? = null

        val shows = mutableListOf<Int>()
        val sessions = mutableListOf<Session>()
        private var current: Session? = null

        val switch = AssistantSwitch(
            unavailable = { unavailable },
            isOn = { airplane },
            show = { id ->
                shows += id
                if (delivers) deliver(id)
            },
        )

        inner class Session : SwitchSession {
            val asked = mutableListOf<Boolean>()
            var closed = false

            override fun ask(on: Boolean) {
                check(!closed) { "asked on a closed session" }
                refusal?.let { throw IllegalStateException(it) }
                asked += on
                if (applies) scope.launch {
                    delay(actsAfterMs)
                    airplane = on
                }
            }

            override fun close() {
                closed = true
            }
        }

        /** Android shows the session: the one it has, or a new one. */
        fun deliver(id: Int?) {
            val session = current?.takeUnless { it.closed }
                ?: Session().also { current = it; sessions += it }
            switch.shown(id, session)
        }

        /** Android destroys the session behind our back. */
        fun destroy() {
            current?.let { switch.gone(it) }
            current = null
        }
    }

    private suspend fun failureOf(block: suspend () -> Unit): String? = try {
        block()
        null
    } catch (e: IllegalStateException) {
        e.message
    }

    @Test
    fun `on keeps the session for the off, which closes it`() = runTest {
        val phone = Phone(this)

        phone.switch.setAirplane(true)
        assertTrue(phone.airplane)
        assertFalse(phone.sessions.single().closed)

        phone.switch.setAirplane(false)

        assertFalse(phone.airplane)
        assertEquals(listOf(true, false), phone.sessions.single().asked)
        assertTrue(phone.sessions.single().closed)
        assertEquals(2, phone.shows.size)
    }

    @Test
    fun `nothing is asked when the setting already reads as wanted`() = runTest {
        val phone = Phone(this)

        phone.switch.setAirplane(false)

        assertEquals(emptyList<Int>(), phone.shows)
    }

    @Test
    fun `unavailable throws its reason and shows nothing`() = runTest {
        val phone = Phone(this).apply { unavailable = AssistantAirplane.NOT_STARTED }

        assertEquals(AssistantAirplane.NOT_STARTED, failureOf { phone.switch.setAirplane(true) })
        assertEquals(emptyList<Int>(), phone.shows)
    }

    @Test
    fun `a session that never shows fails after 5 s, and showing up later does nothing`() = runTest {
        val phone = Phone(this).apply { delivers = false }

        val reason = failureOf { phone.switch.setAirplane(true) }

        assertEquals("Android did not open DataProxy's assistant session within 5 s", reason)
        assertEquals(5_000L, currentTime)
        phone.deliver(phone.shows.single())
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList<Boolean>(), phone.sessions.single().asked)
        assertTrue(phone.sessions.single().closed)
        assertFalse(phone.airplane)
    }

    @Test
    fun `a cancelled request never acts`() = runTest {
        val phone = Phone(this).apply { delivers = false }
        val job = launch { phone.switch.setAirplane(true) }
        runCurrent()

        job.cancel()
        runCurrent()
        phone.deliver(phone.shows.single())
        testScheduler.advanceUntilIdle()

        assertEquals(emptyList<Boolean>(), phone.sessions.single().asked)
        assertTrue(phone.sessions.single().closed)
        assertFalse(phone.airplane)
    }

    @Test
    fun `a request still waiting its turn when cancelled shows nothing`() = runTest {
        val phone = Phone(this).apply { delivers = false }
        val first = async { failureOf { phone.switch.setAirplane(true) } }
        val second = launch { phone.switch.setAirplane(true) }
        runCurrent()

        second.cancel()
        first.await()
        testScheduler.advanceUntilIdle()

        assertEquals(1, phone.shows.size)
    }

    @Test
    fun `an on that Android does not apply is taken back`() = runTest {
        val phone = Phone(this).apply { applies = false }

        val reason = failureOf { phone.switch.setAirplane(true) }

        assertEquals("airplane mode still reads off 5 s after DataProxy asked as the assistant app", reason)
        assertEquals(listOf(true, false), phone.sessions.single().asked)
        assertTrue(phone.sessions.single().closed)
    }

    @Test
    fun `an on applied after the caller gave up is undone by the take back`() = runTest {
        // Later than the 5 s the switch waits: on lands at 6 s, off at 11 s.
        val phone = Phone(this).apply { actsAfterMs = 6_000L }

        val reason = failureOf { phone.switch.setAirplane(true) }
        testScheduler.advanceUntilIdle()

        assertTrue(reason!!.startsWith("airplane mode still reads off"))
        assertFalse(phone.airplane)
    }

    @Test
    fun `cancelled after the on was sent takes it back`() = runTest {
        val phone = Phone(this).apply { actsAfterMs = 1_000L }
        val job = launch { phone.switch.setAirplane(true) }
        advanceTimeBy(500L)

        job.cancel()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(true, false), phone.sessions.single().asked)
        assertTrue(phone.sessions.single().closed)
        assertFalse(phone.airplane)
    }

    @Test
    fun `a refused request gives Android's reason and the next try gets a new session`() = runTest {
        val phone = Phone(this)
        phone.switch.setAirplane(true)
        phone.refusal = "Cannot start voice activity on a hidden session"

        assertEquals(phone.refusal, failureOf { phone.switch.setAirplane(false) })
        assertTrue(phone.sessions.single().closed)

        phone.refusal = null
        phone.switch.setAirplane(false)

        assertFalse(phone.airplane)
        assertEquals(2, phone.sessions.size)
        assertEquals(listOf(false), phone.sessions.last().asked)
    }

    @Test
    fun `off works when Android destroyed the session meanwhile`() = runTest {
        val phone = Phone(this)
        phone.switch.setAirplane(true)
        phone.destroy()

        phone.switch.setAirplane(false)

        assertFalse(phone.airplane)
        assertEquals(2, phone.sessions.size)
        assertTrue(phone.sessions.last().closed)
    }

    @Test
    fun `the assist gesture closes at once and asks for nothing`() = runTest {
        val phone = Phone(this)

        phone.deliver(null)

        assertTrue(phone.sessions.single().closed)
        assertEquals(emptyList<Boolean>(), phone.sessions.single().asked)
    }

    @Test
    fun `the assist gesture during a rotation leaves the kept session alone`() = runTest {
        val phone = Phone(this)
        phone.switch.setAirplane(true)

        phone.deliver(null)

        assertFalse(phone.sessions.single().closed)
        assertEquals(listOf(true), phone.sessions.single().asked)
    }

    @Test
    fun `release closes the kept session`() = runTest {
        val phone = Phone(this)
        phone.switch.setAirplane(true)

        phone.switch.release()

        assertTrue(phone.sessions.single().closed)
    }

    @Test
    fun `a second request waits for the first`() = runTest {
        val phone = Phone(this)
        launch { phone.switch.setAirplane(true) }
        launch { phone.switch.setAirplane(false) }
        runCurrent()

        assertEquals(1, phone.shows.size)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(true, false), phone.sessions.single().asked)
        assertFalse(phone.airplane)
    }

    @Test
    fun `the restore still runs when a cycle is cancelled with the assistant route`() = runTest {
        val phone = Phone(this)
        var shizukuCalls = 0
        val route = AirplaneRoute(
            assistantProblem = { phone.unavailable },
            assistant = phone.switch::setAirplane,
            shizukuProblem = { "Shizuku is not running" },
            shizuku = { shizukuCalls++ },
        )
        val restorer = AirplaneRestorer(isOn = { phone.airplane }, disable = { route.set(false) })
        var cancelled = false
        val job = launch {
            try {
                restorer.cycle(4_000L, route::set)
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        advanceTimeBy(1_000L)
        assertTrue(phone.airplane)

        job.cancel()
        testScheduler.advanceUntilIdle()

        assertTrue(cancelled)
        assertFalse(phone.airplane)
        assertEquals(0, shizukuCalls)
        assertTrue(phone.sessions.single().closed)
    }
}
