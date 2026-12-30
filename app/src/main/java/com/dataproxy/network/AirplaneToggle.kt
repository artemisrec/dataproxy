package com.dataproxy.network

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import rikka.shizuku.Shizuku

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

    /** Why rotation cannot run right now, or null when it can. */
    fun blocker(): String? = when {
        !ShizukuShell.running() -> "Shizuku is not running; start it in the Shizuku app"
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
            "DataProxy has no Shizuku permission; allow it in the Shizuku prompt"
        else -> null
    }

    /** Shows Shizuku's permission prompt when Shizuku runs and has not granted it. */
    fun requestPermissionIfNeeded() = ShizukuShell.requestPermission()

    /** The airplane-mode setting as the system reports it; readable without Shizuku. */
    fun isOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    /** Runs the "off" command once. Throws when Shizuku is gone or the command fails. */
    suspend fun disable() {
        blocker()?.let { throw IllegalStateException(it) }
        setAirplane(false)
    }

    /** See [AirplaneRestorer.cycle]; the real commands go through Shizuku. */
    suspend fun cycle(restorer: AirplaneRestorer, offMs: Long = 4_000L): String? =
        restorer.cycle(offMs, ::setAirplane)

    private suspend fun setAirplane(on: Boolean) {
        val cmd = listOf("cmd", "connectivity", "airplane-mode", if (on) "enable" else "disable")
        val exit = ShizukuShell.run(cmd).exitCode
        check(exit == 0) { "${cmd.joinToString(" ")} exited $exit" }
    }
}
