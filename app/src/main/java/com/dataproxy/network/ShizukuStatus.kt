package com.dataproxy.network

/** How far DataProxy is from being able to run commands through Shizuku. */
sealed interface ShizukuStatus {
    data object NotInstalled : ShizukuStatus
    /** Installed, but we hold no connection to its server. */
    data object NotRunning : ShizukuStatus
    /** [refused]: Shizuku will show no prompt any more, only its own app can allow us. */
    data class NotAllowed(val refused: Boolean) : ShizukuStatus
    data object Ready : ShizukuStatus
}
