package com.dataproxy.network

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import com.dataproxy.assistant.AssistantAirplane
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * Switches airplane mode off and on. On the carriers tried, only a full radio
 * detach like this gets a new public IPv4: releasing our cellular request
 * or toggling mobile data keeps the LTE bearer, and with it the address.
 *
 * An ordinary app may not do it. DataProxy does as the phone's assistant app
 * ([AssistantAirplane]), and otherwise through Shizuku, which runs commands
 * with adb (shell uid) rights; [AirplaneRoute] picks.
 *
 * Airplane mode also takes Wi-Fi down for a few seconds; Android brings it
 * back by itself when the user had it on.
 */
object AirplaneToggle {

    private const val TAG = "AirplaneToggle"

    /** Why rotation cannot run right now, or null when it can. */
    fun blocker(context: Context): String? = route(context).blocker()

    /**
     * Shows Shizuku's permission prompt when Shizuku runs and has not granted
     * it, unless DataProxy is the assistant app and does not need it.
     */
    fun requestPermissionIfNeeded(context: Context) {
        if (!AssistantAirplane.isRole(context)) ShizukuShell.requestPermission()
    }

    /** The airplane-mode setting as the system reports it. */
    fun isOn(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    /** Runs the "off" command once. Throws when neither route does it. */
    suspend fun disable(context: Context) = route(context).set(false)

    /** See [AirplaneRestorer.cycle]. */
    suspend fun cycle(context: Context, restorer: AirplaneRestorer, offMs: Long = 4_000L): String? =
        try {
            restorer.cycle(offMs, route(context)::set)
        } finally {
            // The "off" may have gone through Shizuku, leaving the session open.
            withContext(NonCancellable) { AssistantAirplane.release(context) }
        }

    private fun route(context: Context): AirplaneRoute {
        val app = context.applicationContext
        return AirplaneRoute(
            assistantProblem = { AssistantAirplane.problem(app) },
            assistant = { on -> AssistantAirplane.setAirplane(app, on) },
            shizukuProblem = ::shizukuProblem,
            shizuku = ::setThroughShizuku,
            log = { Log.w(TAG, it) },
        )
    }

    private fun shizukuProblem(): String? = when {
        !ShizukuShell.running() -> "Shizuku is not running"
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED ->
            "Shizuku has not allowed it"
        else -> null
    }

    private suspend fun setThroughShizuku(on: Boolean) {
        val cmd = listOf("cmd", "connectivity", "airplane-mode", if (on) "enable" else "disable")
        val exit = ShizukuShell.run(cmd).exitCode
        check(exit == 0) { "${cmd.joinToString(" ")} exited $exit" }
    }
}
