package com.dataproxy.assistant

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.util.Log
import com.dataproxy.network.AirplaneToggle
import com.dataproxy.service.ProxyService
import kotlinx.coroutines.Dispatchers

/**
 * Airplane mode through DataProxy's role as the phone's assistant app, which
 * Android allows to switch it. Unlike Shizuku it is still there after a
 * restart. See [AssistantSwitch] for how one change goes.
 */
object AssistantAirplane {

    const val NOT_ASSISTANT = "DataProxy is not the assistant app"
    const val NOT_STARTED = "DataProxy is the assistant app but Android has not started it yet"

    /** The session argument that names one of our own requests. */
    internal const val REQUEST_ID = "com.dataproxy.assistant.REQUEST_ID"

    private const val TAG = "AssistantAirplane"
    private const val PREF_WAS_ASSISTANT = "assistant_was_ours"

    private var switch: AssistantSwitch? = null

    /** Android's own check: DataProxy is the current assistant. */
    fun isRole(context: Context): Boolean =
        runCatching {
            VoiceInteractionService.isActiveService(
                context, ComponentName(context, AssistantService::class.java),
            )
        }.getOrDefault(false)

    /** The assistant route works now: we hold the role and Android has started our service. */
    fun active(context: Context): Boolean = problem(context) == null

    /** Why the assistant route cannot be used, or null when it can. */
    fun problem(context: Context): String? = when {
        !isRole(context) -> NOT_ASSISTANT
        AssistantService.connected == null -> NOT_STARTED
        else -> null
    }

    /** Returns when the setting reads [on], throws with a readable reason otherwise. */
    suspend fun setAirplane(context: Context, on: Boolean) = switch(context).setAirplane(on)

    suspend fun release(context: Context) = switch(context).release()

    /** DataProxy has been the assistant on this phone, so losing the role is worth saying. */
    fun wasRole(context: Context): Boolean = prefs(context).getBoolean(PREF_WAS_ASSISTANT, false)

    internal fun rememberRole(context: Context) {
        prefs(context).edit().putBoolean(PREF_WAS_ASSISTANT, true).apply()
    }

    /**
     * The manifest ships the three services disabled, so that DataProxy is not
     * offered as an assistant on ordinary phones. Only setup turns them on.
     */
    fun setComponentsEnabled(context: Context, enabled: Boolean) {
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        for (component in listOf(
            AssistantService::class.java,
            AssistantSessionService::class.java,
            AssistantRecognitionService::class.java,
        )) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, component), state, PackageManager.DONT_KILL_APP,
            )
        }
    }

    @Synchronized
    internal fun switch(context: Context): AssistantSwitch {
        switch?.let { return it }
        val app = context.applicationContext
        return AssistantSwitch(
            unavailable = { problem(app) },
            isOn = { AirplaneToggle.isOn(app) },
            show = { id ->
                val service = checkNotNull(AssistantService.connected) { NOT_STARTED }
                service.showSession(Bundle().apply { putInt(REQUEST_ID, id) }, 0)
            },
            main = Dispatchers.Main.immediate,
            log = { Log.w(TAG, it) },
        ).also { switch = it }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(ProxyService.PREFS_NAME, Context.MODE_PRIVATE)
}
