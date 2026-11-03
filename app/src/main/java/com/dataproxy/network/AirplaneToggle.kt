package com.dataproxy.network

import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess

/**
 * Switches airplane mode off and on through Shizuku, which runs commands
 * with adb (shell uid) rights. On the carriers tried, only a full radio
 * detach like this gets a new public IPv4: releasing our cellular request
 * or toggling mobile data keeps the LTE bearer, and with it the address.
 *
 * Airplane mode also takes Wi-Fi down for a few seconds; Android brings it
 * back by itself when the user had it on.
 */
object AirplaneToggle {

    private const val REQUEST_CODE = 4242

    /** Why rotation cannot run right now, or null when it can. */
    fun blocker(): String? = when {
        !Shizuku.pingBinder() -> "Shizuku is not running; start it in the Shizuku app"
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
            "DataProxy has no Shizuku permission; allow it in the Shizuku prompt"
        else -> null
    }

    /** Shows Shizuku's permission prompt when Shizuku runs and has not granted it. */
    fun requestPermissionIfNeeded() {
        if (Shizuku.pingBinder() && !Shizuku.shouldShowRequestPermissionRationale() &&
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
        ) {
            Shizuku.requestPermission(REQUEST_CODE)
        }
    }

    /** Airplane mode on, wait [offMs], off again. Throws when a command fails. */
    suspend fun cycle(offMs: Long = 4_000L) {
        setAirplane(true)
        try {
            delay(offMs)
        } finally {
            // Even when cancelled (proxy stopped mid-rotation): a phone left
            // in airplane mode has neither cellular nor Wi-Fi.
            withContext(NonCancellable) { setAirplane(false) }
        }
    }

    private suspend fun setAirplane(on: Boolean) = withContext(Dispatchers.IO) {
        val cmd = arrayOf("cmd", "connectivity", "airplane-mode", if (on) "enable" else "disable")
        val process = newProcess.invoke(null, cmd, null, null) as ShizukuRemoteProcess
        val exit = process.waitFor()
        check(exit == 0) { "${cmd.joinToString(" ")} exited $exit" }
    }

    // Shizuku 13 made newProcess private in favour of a bound UserService;
    // for two one-line shell commands the reflective call is far simpler.
    private val newProcess = Shizuku::class.java.getDeclaredMethod(
        "newProcess",
        Array<String>::class.java,
        Array<String>::class.java,
        String::class.java,
    ).apply { isAccessible = true }
}
