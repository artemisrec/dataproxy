package com.dataproxy.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.dataproxy.assistant.AssistantAirplane
import com.dataproxy.network.CommandResult
import com.dataproxy.network.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.lang.reflect.InvocationTargetException

/** What "Set up this phone" does, in the order it does it. */
enum class SetupStep { Assistant, SecureSettings, WifiRadios, Notifications, Battery }

/** What the phone itself reports. Every setup step is read back through this. */
interface PhoneReads {
    val sdk: Int
    /** Android's own check that DataProxy is the current assistant app. */
    fun isAssistant(): Boolean
    fun hasSecureSettings(): Boolean
    /** Settings.Global `airplane_mode_radios`: what airplane mode switches off. */
    fun airplaneRadios(): String?
    fun notificationsAllowed(): Boolean
    fun batteryExempt(): Boolean
}

private const val WIFI = "wifi"

/** Android applies the assistant role with a delay. */
private const val ASSISTANT_WAIT_MS = 5_000L
private const val ASSISTANT_POLL_MS = 100L

private fun isWifi(entry: String) = entry.trim() == WIFI

/**
 * True when airplane mode leaves Wi-Fi alone. A missing list (null) does not:
 * Android then applies its own default, which switches Wi-Fi off. An empty one
 * lists nothing, so it does.
 */
fun keepsWifi(radios: String?): Boolean = radios != null && radios.split(',').none(::isWifi)

/** The list without Wi-Fi, every other entry as it was and in its order. */
fun withoutWifi(radios: String): String = radios.split(',').filterNot(::isWifi).joinToString(",")

/**
 * A gateway phone must keep Wi-Fi through the airplane cycle of an IP change,
 * and the system can put `wifi` back in the list (seen after updates). With
 * the permission from setup this needs no Shizuku. A missing list is left
 * alone, DataProxy does not guess what belongs in it. Never throws.
 */
fun repairAirplaneRadios(reads: PhoneReads, write: (String) -> Unit, log: (String) -> Unit) {
    try {
        if (!reads.hasSecureSettings()) return
        val radios = reads.airplaneRadios() ?: return
        if (keepsWifi(radios)) return
        write(withoutWifi(radios))
        log("removed wifi from airplane_mode_radios again")
    } catch (e: Exception) {
        log("could not repair airplane_mode_radios: $e")
    }
}

/**
 * The part of setting up a gateway phone that needs shell rights, run through
 * Shizuku. Each step is skipped when the phone already reports it done, and is
 * read back afterwards: an exit code alone proves nothing. [packageName] is
 * our own (debug builds carry a suffix); nothing typed by a user reaches a
 * command.
 */
class PhoneSetup(
    private val shell: Shell,
    private val reads: PhoneReads,
    private val packageName: String,
    /** Turns our assistant services on or off; the manifest ships them off. */
    private val enableAssistant: (Boolean) -> Unit,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    /** Runs every step, a failure stops none, and returns why each failed one did. */
    suspend fun run(): Map<SetupStep, String> {
        val failures = LinkedHashMap<SetupStep, String>()
        for (step in SetupStep.entries) {
            try {
                runStep(step)?.let { failures[step] = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val cause = (e as? InvocationTargetException)?.targetException ?: e
                failures[step] = cause.message ?: cause.javaClass.simpleName
            }
        }
        return failures
    }

    /** Null when the step is in place afterwards, else why it is not. */
    private suspend fun runStep(step: SetupStep): String? {
        if (done(step)) return null
        if (step == SetupStep.Assistant) return becomeAssistant()
        val result = shell.run(command(step))
        if (done(step)) return null
        return notApplied(result)
    }

    private suspend fun becomeAssistant(): String? {
        try {
            enableAssistant(true)
            val result = shell.run(command(SetupStep.Assistant))
            var waited = 0L
            while (!reads.isAssistant()) {
                if (waited >= ASSISTANT_WAIT_MS) return notApplied(result)
                pause(ASSISTANT_POLL_MS)
                waited += ASSISTANT_POLL_MS
            }
            return null
        } finally {
            // Refused or cut off: DataProxy must not stay on the list of assistants.
            if (!reads.isAssistant()) enableAssistant(false)
        }
    }

    private fun notApplied(result: CommandResult): String {
        val said = result.output.ifEmpty { "no output" }
        return "Android did not apply it (exit code ${result.exitCode}, $said)"
    }

    private fun done(step: SetupStep): Boolean = when (step) {
        SetupStep.Assistant -> reads.isAssistant()
        SetupStep.SecureSettings -> reads.hasSecureSettings()
        SetupStep.WifiRadios -> keepsWifi(reads.airplaneRadios())
        SetupStep.Notifications -> reads.sdk < Build.VERSION_CODES.TIRAMISU || reads.notificationsAllowed()
        SetupStep.Battery -> reads.batteryExempt()
    }

    private fun command(step: SetupStep): List<String> = when (step) {
        SetupStep.Assistant ->
            listOf("cmd", "role", "add-role-holder", "android.app.role.ASSISTANT", packageName)
        SetupStep.SecureSettings ->
            listOf("pm", "grant", packageName, "android.permission.WRITE_SECURE_SETTINGS")
        SetupStep.WifiRadios -> {
            // Without a list Android's default applies, Wi-Fi included. Writing
            // one of our own would guess at the phone's other radios, so the
            // step fails and says so instead.
            val radios = checkNotNull(reads.airplaneRadios()) {
                "this phone has no airplane mode radio list, nothing was changed"
            }
            listOf("settings", "put", "global", "airplane_mode_radios", withoutWifi(radios))
        }
        SetupStep.Notifications ->
            listOf("pm", "grant", packageName, "android.permission.POST_NOTIFICATIONS")
        SetupStep.Battery -> listOf("cmd", "deviceidle", "whitelist", "+$packageName")
    }
}

class AndroidPhoneReads(private val context: Context) : PhoneReads {
    override val sdk: Int get() = Build.VERSION.SDK_INT

    override fun isAssistant(): Boolean = AssistantAirplane.isRole(context)

    override fun hasSecureSettings(): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    override fun airplaneRadios(): String? =
        Settings.Global.getString(context.contentResolver, Settings.Global.AIRPLANE_MODE_RADIOS)

    override fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    override fun batteryExempt(): Boolean = OemHelper.isIgnoringBatteryOptimizations(context)

    fun writeAirplaneRadios(radios: String) {
        Settings.Global.putString(context.contentResolver, Settings.Global.AIRPLANE_MODE_RADIOS, radios)
    }
}
