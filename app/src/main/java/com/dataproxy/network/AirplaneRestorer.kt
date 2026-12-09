package com.dataproxy.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException

/**
 * Gets airplane mode back to off and proves it by reading the setting back.
 *
 * A phone left in airplane mode has neither Wi-Fi nor cellular, so the gateway
 * link can never come back by itself. The "off" command can fail (Shizuku died
 * with the Wi-Fi it ran over, a binder error) or be accepted without the
 * setting changing, so every try is verified with [isOn] (in the app,
 * `Settings.Global.AIRPLANE_MODE_ON`, readable without Shizuku) and retried
 * after a growing pause.
 *
 * The Android pieces come in as functions so the retry logic runs on the JVM
 * with virtual time.
 */
class AirplaneRestorer(
    /** The airplane-mode setting as the system reports it. */
    private val isOn: () -> Boolean,
    /** Runs the "off" command; throws when it fails. */
    private val disable: suspend () -> Unit,
    private val log: (String) -> Unit = {},
    /** Pause after try 1, 2, ...; there is one more try than there are pauses. About 60 s in all. */
    private val backoffMs: List<Long> = DEFAULT_BACKOFF_MS,
) {
    /**
     * Issue "off" until the setting reads off. Null on success, otherwise the
     * reason for the last failure. Never throws except for cancellation.
     * With [onlyIfOn] a setting that already reads off returns at once,
     * without issuing the command.
     */
    suspend fun ensureOff(onlyIfOn: Boolean = false): String? {
        if (onlyIfOn && !isOn()) return null
        var reason = "unknown"
        for (i in 0..backoffMs.size) {
            val n = i + 1
            val failure = try {
                disable()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                describe(e)
            }
            if (!isOn()) {
                log("airplane mode off after try $n" + (failure?.let { " (command reported: $it)" } ?: ""))
                return null
            }
            reason = failure ?: "the setting still reads on"
            log("airplane mode still on after try $n of ${backoffMs.size + 1}: $reason")
            if (i < backoffMs.size) delay(backoffMs[i])
        }
        return reason
    }

    /**
     * Airplane mode on through [setAirplane], wait [offMs], then [ensureOff].
     * Returns null when the setting reads off at the end, otherwise why it is
     * stuck on. The restore runs even when cancelled, and also when the "on"
     * command threw: Shizuku can die with the Wi-Fi after the setting already
     * flipped, which is the likely way to end up stuck. A stuck phone is
     * returned (never hidden by the "on" failure); otherwise the "on" failure
     * or cancellation is rethrown.
     */
    suspend fun cycle(offMs: Long, setAirplane: suspend (Boolean) -> Unit): String? {
        var failure: Throwable? = null
        try {
            setAirplane(true)
            delay(offMs)
        } catch (e: Throwable) {
            failure = e
        }
        // Even when cancelled (proxy stopped mid-rotation): a phone left
        // in airplane mode has neither cellular nor Wi-Fi.
        val stuck = withContext(NonCancellable) { ensureOff(onlyIfOn = failure != null) }
        if (failure is CancellationException) throw failure
        if (stuck != null) return stuck
        failure?.let { throw it }
        return null
    }

    companion object {
        /** 1 + 2 + 4 + 8 + 16 + 29 = 60 s between seven tries. */
        val DEFAULT_BACKOFF_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 29_000L)

        /** The reason text the gateway shows for a rotation that ended with airplane mode on. */
        fun stuckMessage(reason: String) = "airplane mode stuck on: $reason"

        fun describe(e: Throwable): String {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            return cause.message?.takeIf { it.isNotBlank() } ?: cause.javaClass.simpleName
        }
    }
}
