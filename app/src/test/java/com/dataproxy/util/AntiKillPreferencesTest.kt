package com.dataproxy.util

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class AntiKillPreferencesTest {

    /** Only the boolean read is used here. */
    private class Saved(private val values: Map<String, Boolean>) : SharedPreferences {
        override fun getBoolean(key: String?, defValue: Boolean) = values[key] ?: defValue
        override fun contains(key: String?) = key in values
        override fun getAll() = values
        override fun getString(key: String?, defValue: String?) = error("unused")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = error("unused")
        override fun getInt(key: String?, defValue: Int) = error("unused")
        override fun getLong(key: String?, defValue: Long) = error("unused")
        override fun getFloat(key: String?, defValue: Float) = error("unused")
        override fun edit() = error("unused")
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = error("unused")
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = error("unused")
    }

    private fun autoStart(saved: Boolean?, enrollAvailable: Boolean): Boolean {
        val values = saved?.let { mapOf("autostart_on_boot" to it) }.orEmpty()
        return AntiKillPreferences.autoStartOnBoot(Saved(values), enrollAvailable)
    }

    @Test
    fun `without a saved choice it is on exactly in builds with an enroll key`() {
        assertEquals(true, autoStart(saved = null, enrollAvailable = true))
        assertEquals(false, autoStart(saved = null, enrollAvailable = false))
    }

    @Test
    fun `a saved choice wins over the build`() {
        assertEquals(false, autoStart(saved = false, enrollAvailable = true))
        assertEquals(true, autoStart(saved = true, enrollAvailable = false))
    }
}
