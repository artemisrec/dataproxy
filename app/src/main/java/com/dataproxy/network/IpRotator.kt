package com.dataproxy.network

/**
 * One IP rotation: read the public IP, cycle the radio, read it again, and
 * cycle again (up to [maxAttempts] times) while the carrier keeps handing
 * back the same address.
 *
 * The Android pieces come in as functions so the logic is testable on the
 * JVM; [com.dataproxy.service.ProxyService] wires them to [AirplaneToggle],
 * [CellularNetworkProvider] and [PublicIpProbe]. One at a time is the
 * caller's job ([RotationGate], shared by ControlServer and GatewayTunnel).
 */
class IpRotator(
    /** Why rotation cannot run (e.g. no way to switch airplane mode), or null. */
    val blocker: () -> String?,
    /** Public IPv4 over the current cellular network, null when there is none. */
    private val currentIp: suspend () -> String?,
    /** Cycle the radio and wait for cellular to come back; false on failure. */
    private val reconnect: suspend () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxAttempts: Int = 3,
    /**
     * Read after [reconnect] fails: why the cycle left airplane mode on, or
     * null when it did not. Lets the result say so instead of blaming mobile data.
     */
    private val airplaneStuck: () -> String? = { null },
) {
    sealed interface Result {
        data class Rotated(val oldIp: String, val newIp: String, val attempts: Int, val millis: Long) : Result
        data class Unchanged(val ip: String, val attempts: Int, val millis: Long) : Result
        data class NotReady(val reason: String) : Result
        data object NoMobileData : Result
        /** The cycle could not switch airplane mode back off; [reason] says why. */
        data class AirplaneStuck(val reason: String) : Result
    }

    suspend fun rotate(): Result {
        blocker()?.let { return Result.NotReady(it) }
        val started = clock()
        val oldIp = currentIp() ?: return Result.NoMobileData
        repeat(maxAttempts) { i ->
            if (!reconnect()) return airplaneStuck()?.let { Result.AirplaneStuck(it) } ?: Result.NoMobileData
            val newIp = currentIp() ?: return Result.NoMobileData
            if (newIp != oldIp) return Result.Rotated(oldIp, newIp, i + 1, clock() - started)
        }
        return Result.Unchanged(oldIp, maxAttempts, clock() - started)
    }
}
