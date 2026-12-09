package com.dataproxy.network

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Brings the gateway link back when it has been down too long.
 *
 * Seen in prod: after an airplane-mode rotation the phone never dialled the
 * gateway again, because airplane mode stayed on or Wi-Fi never reported
 * itself back to the (listen-only) network callback. The tunnel waits for
 * Wi-Fi with no timeout, so something outside it has to notice.
 *
 * Once [status] has not been [GatewayStatus.Connected] for [downAfterMs] it
 * runs [recover], then waits another [downAfterMs] and, while the link is
 * still down, runs it again. A link that comes up in between starts the
 * count over. Time is the coroutine's own, so tests use virtual time.
 */
class GatewayWatchdog(
    private val status: StateFlow<GatewayStatus>,
    /** Airplane mode off if it is on, Wi-Fi callback re-registered. Must not throw. */
    private val recover: suspend () -> Unit,
    private val downAfterMs: Long = DOWN_AFTER_MS,
    private val log: (String) -> Unit = {},
) {
    /** Runs until cancelled. */
    suspend fun run() {
        while (true) {
            if (status.value is GatewayStatus.Connected) {
                status.first { it !is GatewayStatus.Connected }
                continue
            }
            val recovered = withTimeoutOrNull(downAfterMs) {
                status.first { it is GatewayStatus.Connected }
            }
            if (recovered != null) continue
            log("gateway link down for ${downAfterMs / 1000} s (status ${status.value}), recovering")
            recover()
        }
    }

    companion object {
        const val DOWN_AFTER_MS = 180_000L
    }
}
