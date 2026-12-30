package com.dataproxy.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The public cellular IP the gateway hello carries: when to look it up, when
 * to try again, and when to say it changed.
 *
 * It is looked up at [start] and again when cellular comes back on a new
 * network, retried every [retryMs] until a lookup succeeds. A rotation brings
 * its own result. A failed lookup never blanks the IP already known.
 *
 * One instance per gateway start; after [stop] it does nothing. The Android
 * pieces come in as functions so the logic runs on the JVM with virtual time.
 */
class PublicIpTracker(
    private val scope: CoroutineScope,
    /** One lookup over cellular, null when it failed. */
    private val lookup: suspend () -> String?,
    /** The IP has a new value; read it from [ip]. */
    private val onChange: () -> Unit,
    /** While true, a new cellular network is left alone: the rotation reports the IP itself. */
    private val isRotating: () -> Boolean,
    private val retryMs: Long = RETRY_MS,
    private val log: (String) -> Unit = {},
) {
    /** The newest known public IP, null until one is known. */
    @Volatile var ip: String? = null
        private set

    private val lock = Any()
    private var job: Job? = null
    private var network: Any? = null
    private var stopped = false
    /** Bumped whenever a running lookup becomes outdated, so its answer is dropped. */
    private var generation = 0

    /** Look the IP up for the first time, on [network] (null while there is none). */
    fun start(network: Any?) {
        synchronized(lock) { this.network = network }
        refresh()
    }

    /** Cellular is up on [network]. Looks the IP up again when it is not the one seen last. */
    fun networkAvailable(network: Any) {
        synchronized(lock) {
            if (network == this.network) return
            this.network = network
        }
        if (!isRotating()) refresh()
    }

    /**
     * A rotation ended. [newIp] is the IP it read at the end; null when it
     * could not read one, so it is looked up here instead.
     */
    fun rotationFinished(newIp: String?) {
        if (newIp == null) {
            refresh()
            return
        }
        val changed = synchronized(lock) {
            if (stopped) return
            generation++
            job?.cancel()
            set(newIp)
        }
        if (changed) onChange()
    }

    /** Idempotent. Cancels the lookup and drops whatever it still returns. */
    fun stop() = synchronized(lock) {
        stopped = true
        generation++
        job?.cancel()
        job = null
    }

    private fun refresh(): Unit = synchronized(lock) {
        if (stopped) return
        job?.cancel()
        val mine = ++generation
        job = scope.launch {
            while (true) {
                val found = try {
                    lookup()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("public IP lookup failed: $e")
                    null
                }
                if (found != null) {
                    val changed = synchronized(lock) { mine == generation && set(found) }
                    if (changed) onChange()
                    return@launch
                }
                log("public IP unknown, next lookup in ${retryMs / 1000} s")
                delay(retryMs)
            }
        }
    }

    /** The only write of [ip]; call under [lock]. True when the value really changed. */
    private fun set(value: String): Boolean {
        if (value == ip) return false
        ip = value
        return true
    }

    companion object {
        const val RETRY_MS = 60_000L
    }
}
