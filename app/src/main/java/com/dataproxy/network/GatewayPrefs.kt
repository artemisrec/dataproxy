package com.dataproxy.network

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import com.dataproxy.BuildConfig
import com.dataproxy.service.ProxyService

/**
 * The gateway settings that self-enrollment adds, over `dataproxy_prefs`.
 * Without a compiled-in enroll key ([enrollKey] empty) none of it applies and
 * the Gateway card works as before.
 */
object GatewayPrefs {
    val enrollKey: String get() = BuildConfig.GATEWAY_ENROLL_KEY
    val enrollAvailable: Boolean get() = enrollKey.isNotEmpty()

    /** With a key compiled in, the gateway is on until the user flips the switch. */
    fun enabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(ProxyService.PREF_GATEWAY_ENABLED, enrollAvailable)

    /**
     * True when the token is the self-generated one and ENROLL applies.
     * A token already typed before enrollment existed (it differs from the
     * self token and the switch was never set) counts as a typed one.
     */
    fun selfEnrollActive(prefs: SharedPreferences): Boolean {
        val manual = if (prefs.contains(ProxyService.PREF_GATEWAY_TOKEN_MANUAL))
            prefs.getBoolean(ProxyService.PREF_GATEWAY_TOKEN_MANUAL, false) else null
        val token = prefs.getString(ProxyService.PREF_GATEWAY_TOKEN, "").orEmpty()
        val self = prefs.getString(ProxyService.PREF_GATEWAY_TOKEN_SELF, "").orEmpty()
        return when (GatewayIdentity.mode(enrollKey, manual, token, self)) {
            GatewayIdentity.Mode.SELF -> true
            GatewayIdentity.Mode.ADOPT_TYPED -> {
                prefs.edit().putBoolean(ProxyService.PREF_GATEWAY_TOKEN_MANUAL, true).apply()
                false
            }
            GatewayIdentity.Mode.NO_KEY, GatewayIdentity.Mode.MANUAL -> false
        }
    }

    /**
     * The self-generated token, made on first use and then never changed
     * (until the app's data is reset). Also put in `gateway_token`.
     */
    fun ensureSelfToken(prefs: SharedPreferences): String {
        val existing = prefs.getString(ProxyService.PREF_GATEWAY_TOKEN_SELF, "").orEmpty()
        val token = existing.ifEmpty { GatewayIdentity.newToken() }
        prefs.edit()
            .putString(ProxyService.PREF_GATEWAY_TOKEN_SELF, token)
            .putString(ProxyService.PREF_GATEWAY_TOKEN, token)
            .apply()
        return token
    }

    /** Switch between the self-generated token and one the user types. */
    fun setManual(prefs: SharedPreferences, manual: Boolean): String {
        val token = if (manual) "" else ensureSelfToken(prefs)
        prefs.edit()
            .putBoolean(ProxyService.PREF_GATEWAY_TOKEN_MANUAL, manual)
            .putString(ProxyService.PREF_GATEWAY_TOKEN, token)
            .apply()
        return token
    }

    fun deviceName(context: Context): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()
        return GatewayIdentity.deviceName(Build.MODEL, androidId)
    }

    fun phoneIdStore(prefs: SharedPreferences) = object : PhoneIdStore {
        override var phoneId: String?
            get() = prefs.getString(ProxyService.PREF_GATEWAY_PHONE_ID, null)?.takeIf { it.isNotEmpty() }
            set(value) {
                prefs.edit().apply {
                    if (value == null) remove(ProxyService.PREF_GATEWAY_PHONE_ID)
                    else putString(ProxyService.PREF_GATEWAY_PHONE_ID, value)
                }.apply()
            }
    }
}
