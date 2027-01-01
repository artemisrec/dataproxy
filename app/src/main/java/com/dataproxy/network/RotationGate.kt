package com.dataproxy.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The one-rotation-at-a-time guard, shared by every way a rotation can be
 * asked for: the LAN [com.dataproxy.control.ControlServer] and the call-in
 * [GatewayTunnel]. Two airplane cycles at once would fight over the radio, so
 * a second request is refused while one runs, whichever side it came from.
 */
class RotationGate(
    private val rotator: IpRotator,
    /** Every finished rotation, whoever started it. */
    private val onResult: (IpRotator.Result) -> Unit = {},
) {
    sealed interface Attempt {
        data class Started(val job: Job) : Attempt
        /** Another rotation is running. */
        data object Busy : Attempt
        /** [IpRotator.blocker] named a reason, such as no way to switch airplane mode. */
        data class Blocked(val reason: String) : Attempt
    }

    private var running: Job? = null

    /** True while a rotation runs, so nothing else touches airplane mode meanwhile. */
    @get:Synchronized
    val isRunning: Boolean get() = running?.isActive == true

    /**
     * Start a rotation on [scope] unless one is running or it is blocked.
     * [onStart] runs under the guard just before the rotation launches, so
     * anything it does is ordered before [onDone]; [onDone] is skipped when
     * [scope] is cancelled first.
     */
    @Synchronized
    fun tryStart(
        scope: CoroutineScope,
        onStart: () -> Unit = {},
        onDone: (IpRotator.Result) -> Unit,
    ): Attempt {
        if (running?.isActive == true) return Attempt.Busy
        rotator.blocker()?.let { return Attempt.Blocked(it) }
        onStart()
        val job = scope.launch {
            val result = rotator.rotate()
            onResult(result)
            onDone(result)
        }
        running = job
        return Attempt.Started(job)
    }

    companion object {
        /** The refusal text for [Attempt.Busy], same on the LAN and gateway side. */
        const val BUSY = "a rotation is already running"
    }
}
