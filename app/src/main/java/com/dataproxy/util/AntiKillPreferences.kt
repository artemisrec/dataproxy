package com.dataproxy.util

import android.content.Context
import android.content.SharedPreferences
import com.dataproxy.network.GatewayPrefs
import com.dataproxy.service.ProxyService

/**
 * Anti-Kill persistence, kept in the same [ProxyService.PREFS_NAME] file the
 * rest of the app uses.
 *
 * - [autoStartOnBoot] gates whether [com.dataproxy.service.BootReceiver]
 *   relaunches the proxy after a reboot. Until the user flips the switch it
 *   is on in builds with an enroll key (gateway phones) and off otherwise.
 * - the per-[AntiKillStep] flags only cover the manual OEM steps, the user
 *   ticks "I've done this" because the system can't report those settings.
 *   Auto-detectable steps are read live and never persisted here.
 */
object AntiKillPreferences {
    private const val KEY_AUTOSTART = "autostart_on_boot"
    private fun stepKey(step: AntiKillStep) = "antikill_step_${step.name}"

    private fun prefs(context: Context) =
        context.getSharedPreferences(ProxyService.PREFS_NAME, Context.MODE_PRIVATE)

    fun autoStartOnBoot(context: Context): Boolean =
        autoStartOnBoot(prefs(context), GatewayPrefs.enrollAvailable)

    /** A saved choice wins; without one a gateway phone starts by itself. */
    internal fun autoStartOnBoot(prefs: SharedPreferences, enrollAvailable: Boolean): Boolean =
        prefs.getBoolean(KEY_AUTOSTART, enrollAvailable)

    fun setAutoStartOnBoot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTOSTART, enabled).apply()
    }

    fun stepDone(context: Context, step: AntiKillStep): Boolean =
        prefs(context).getBoolean(stepKey(step), false)

    fun setStepDone(context: Context, step: AntiKillStep, done: Boolean) {
        prefs(context).edit().putBoolean(stepKey(step), done).apply()
    }
}
