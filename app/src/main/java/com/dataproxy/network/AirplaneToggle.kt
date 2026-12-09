package com.dataproxy.network

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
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
