@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.dataproxy.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

class PublicIpTrackerTest {

    /** A tracker whose lookups answer what [answer] holds, recording when they ran and what it published. */
    private class Fixture(private val test: TestScope) {
        var answer: suspend () -> String? = { null }
        var rotating = false
        val lookups = mutableListOf<Long>()
        val published = mutableListOf<String?>()
        lateinit var tracker: PublicIpTracker

        init {
            tracker = PublicIpTracker(
                scope = test.backgroundScope,
                lookup = {
                    lookups += test.currentTime
                    answer()
                },
                onChange = { published += tracker.ip },
                isRotating = { rotating },
            )
        }

        fun advance(ms: Long) {
            test.advanceTimeBy(ms)
            test.runCurrent()
        }

        /** Started on "net-1" with [ip] already found. */
        fun startedWith(ip: String) {
            answer = { ip }
            tracker.start("net-1")
            test.runCurrent()
        }

        /** A lookup that, like the blocking HTTP fetch, answers even after it was cancelled. */
        fun slowLookup(): CompletableDeferred<String?> {
            val reply = CompletableDeferred<String?>()
            answer = { withContext(NonCancellable) { reply.await() } }
            return reply
        }
    }

    private fun fixture(body: Fixture.() -> Unit) = runTest { Fixture(this).body() }

    @Test
    fun `publishes when the IP becomes known and when it changes, not when it is the same`() = fixture {
        startedWith("1.1.1.1")
        assertEquals(listOf("1.1.1.1"), published)

        tracker.networkAvailable("net-2")
        advance(0)
        assertEquals("looked up again", 2, lookups.size)
        assertEquals(listOf("1.1.1.1"), published)

        answer = { "2.2.2.2" }
        tracker.networkAvailable("net-3")
        advance(0)
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), published)
    }

    @Test
    fun `a failed lookup is tried again every 60 s until the IP is known`() = fixture {
        tracker.start("net-1")
        advance(59_999)
        assertEquals(listOf(0L), lookups)
        advance(1)
        assertEquals(listOf(0L, 60_000L), lookups)

        answer = { "1.1.1.1" }
        advance(60_000)
        assertEquals(listOf("1.1.1.1"), published)
        advance(600_000)
        assertEquals("stops once known", listOf(0L, 60_000L, 120_000L), lookups)
    }

    @Test
    fun `a lookup that throws is tried again`() = fixture {
        answer = { error("too many requests") }
        tracker.start("net-1")
        advance(0)
        answer = { "1.1.1.1" }
        advance(60_000)
        assertEquals("1.1.1.1", tracker.ip)
    }

    @Test
    fun `on a new network a failed lookup keeps the old IP and goes on retrying`() = fixture {
        startedWith("1.1.1.1")
        answer = { null }
        tracker.networkAvailable("net-2")
        advance(180_000)
        assertEquals("1.1.1.1", tracker.ip)
        assertEquals(listOf("1.1.1.1"), published)
        assertEquals(listOf(0L, 0L, 60_000L, 120_000L, 180_000L), lookups)

        answer = { "2.2.2.2" }
        advance(60_000)
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), published)
    }

    @Test
    fun `the same network again, or a new one during a rotation, is not looked up`() = fixture {
        startedWith("1.1.1.1")
        tracker.networkAvailable("net-1")
        rotating = true
        tracker.networkAvailable("net-2")
        advance(600_000)
        assertEquals(listOf(0L), lookups)
    }

    @Test
    fun `a lookup started before a rotation does not overwrite its result`() = fixture {
        val reply = slowLookup()
        tracker.start("net-1")
        advance(0)
        tracker.rotationFinished("9.9.9.9")
        reply.complete("1.1.1.1")
        advance(600_000)
        assertEquals("9.9.9.9", tracker.ip)
        assertEquals(listOf("9.9.9.9"), published)
        assertEquals("no more retries", listOf(0L), lookups)
    }

    @Test
    fun `an answer for an earlier network is dropped`() = fixture {
        val reply = slowLookup()
        tracker.start("net-1")
        advance(0)
        answer = { "2.2.2.2" }
        tracker.networkAvailable("net-2")
        advance(0)
        reply.complete("1.1.1.1")
        advance(0)
        assertEquals(listOf("2.2.2.2"), published)
    }

    @Test
    fun `a rotation that could not read an IP is followed by lookups until one is read`() = fixture {
        startedWith("1.1.1.1")
        answer = { null }
        tracker.rotationFinished(null)
        advance(0)
        assertEquals("1.1.1.1", tracker.ip)
        answer = { "3.3.3.3" }
        advance(60_000)
        assertEquals(listOf("1.1.1.1", "3.3.3.3"), published)
    }

    @Test
    fun `stop ends the retries and drops late answers, and may be called twice`() = fixture {
        val reply = slowLookup()
        tracker.start("net-1")
        advance(0)
        tracker.stop()
        tracker.stop()
        reply.complete("1.1.1.1")
        tracker.rotationFinished("2.2.2.2")
        tracker.rotationFinished(null)
        tracker.networkAvailable("net-2")
        advance(600_000)
        assertEquals(null, tracker.ip)
        assertEquals(emptyList<String?>(), published)
        assertEquals(listOf(0L), lookups)
    }
}
