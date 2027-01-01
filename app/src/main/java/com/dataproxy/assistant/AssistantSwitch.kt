package com.dataproxy.assistant

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** The assistant session as [AssistantSwitch] uses it. Main thread only. */
interface SwitchSession {
    /** Ask Android for airplane mode [on] or off; throws when Android refuses. */
    fun ask(on: Boolean)
    fun close()
}

/**
 * One airplane mode change at a time through the assistant session, each proven
 * by reading the setting back.
 *
 * Android only takes the request from the shown session of the current
 * assistant, so a change is two halves: [show] asks Android for the session,
 * and the session hands itself to [shown], which sends the request. What is
 * to be sent lives here, never in the session's arguments: once the caller has
 * given up (timeout or cancellation) there is nothing left to send, so a
 * session that shows up late does nothing. A late "on" would leave the phone
 * without Wi-Fi and cellular.
 *
 * The session is kept after "on" for the "off" that follows and closed after
 * "off", after any failure and by [release]. Every change asks for it anew, so
 * one Android has hidden or destroyed meanwhile is replaced.
 *
 * The Android pieces come in as functions so this runs on the JVM with virtual
 * time.
 */
class AssistantSwitch(
    /** Why the assistant cannot be used right now, or null when it can. */
    private val unavailable: () -> String?,
    /** The airplane mode setting as the system reports it. */
    private val isOn: () -> Boolean,
    /** Ask Android to show our session; it calls [shown] with this id. */
    private val show: (requestId: Int) -> Unit,
    /** Where all of the above and the session are called: the main thread. */
    private val main: CoroutineContext = EmptyCoroutineContext,
    private val log: (String) -> Unit = {},
) {
    private class Request(val id: Int, val on: Boolean) {
        var sent = false
        var failure: Exception? = null
    }

    private val mutex = Mutex()
    private var lastId = 0

    /** The request somebody is waiting for, null between requests. */
    private var pending: Request? = null

    /** The session that took the last request, while we keep it. */
    private var held: SwitchSession? = null

    /**
     * Returns when the setting reads [on]. Throws with a readable reason when
     * it does not within [WAIT_MS].
     */
    suspend fun setAirplane(on: Boolean): Unit = mutex.withLock {
        withContext(main) {
            unavailable()?.let { throw IllegalStateException(it) }
            if (isOn() == on) {
                if (!on) close()
                return@withContext
            }
            val request = Request(++lastId, on)
            pending = request
            var reached = false
            try {
                show(request.id)
                reached = await(request)
                check(reached) {
                    if (request.sent) {
                        "airplane mode still reads ${if (on) "off" else "on"} " +
                            "${WAIT_MS / 1000} s after DataProxy asked as the assistant app"
                    } else {
                        "Android did not open DataProxy's assistant session within ${WAIT_MS / 1000} s"
                    }
                }
            } finally {
                // From here on a session that shows up for this request does nothing.
                pending = null
                withContext(NonCancellable) {
                    if (!reached && on && request.sent) takeBack()
                    if (!reached || !on) close()
                }
            }
        }
    }

    /** The session Android showed, with the id from its arguments (null: not ours). */
    fun shown(requestId: Int?, session: SwitchSession) {
        val request = pending
        if (request == null || request.id != requestId) {
            // The assist gesture, or a request whose caller gave up.
            if (session !== held) finish(session)
            return
        }
        held = session
        try {
            session.ask(request.on)
            request.sent = true
        } catch (e: Exception) {
            request.failure = e
        }
    }

    /** The session Android destroyed. */
    fun gone(session: SwitchSession) {
        if (held === session) held = null
    }

    /** Close the session kept after an "on", when no "off" through it will follow. */
    suspend fun release(): Unit = mutex.withLock { withContext(main) { close() } }

    private suspend fun await(request: Request): Boolean = withTimeoutOrNull(WAIT_MS) {
        while (isOn() != request.on) {
            request.failure?.let { throw it }
            delay(POLL_MS)
        }
        true
    } ?: (isOn() == request.on)

    /**
     * Android was asked for "on" and nobody waits for it any more, yet it may
     * still act. An "off" queued behind it has the last word.
     */
    private suspend fun takeBack() {
        try {
            held?.ask(false)
        } catch (e: Exception) {
            log("could not take back the airplane mode request: $e")
        }
        delay(SETTLE_MS)
    }

    private fun close() {
        val session = held ?: return
        held = null
        finish(session)
    }

    private fun finish(session: SwitchSession) {
        try {
            session.close()
        } catch (e: Exception) {
            log("could not close the assistant session: $e")
        }
    }

    companion object {
        const val WAIT_MS = 5_000L
        const val POLL_MS = 100L
        const val SETTLE_MS = 2_000L
    }
}
