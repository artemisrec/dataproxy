package com.dataproxy.ui.components

import com.dataproxy.network.GatewayStatus
import com.dataproxy.network.ShizukuStatus
import com.dataproxy.util.SetupStep

/** What the Gateway phone card is decided from. */
data class PhoneSetupFacts(
    val gatewayEnabled: Boolean,
    /** DataProxy is the phone's assistant app. */
    val assistant: Boolean,
    /** It is, but Android has not started our assistant service yet. */
    val assistantStarting: Boolean = false,
    /** DataProxy has been the assistant app on this phone before. */
    val wasAssistant: Boolean = false,
    val shizuku: ShizukuStatus,
    /** Shizuku allowed us the last time it was running. */
    val allowedBefore: Boolean,
    /** The phone has restarted since Shizuku last ran. */
    val restartedSinceShizuku: Boolean,
    val wifiStaysOn: Boolean,
    val secureSettings: Boolean,
    val notifications: Boolean,
    val battery: Boolean,
    val gateway: GatewayStatus,
    val selfEnrolled: Boolean,
    /** "Set up this phone" is running. */
    val busy: Boolean = false,
    /** Why steps of the last run failed. */
    val failures: Map<SetupStep, String> = emptyMap(),
)

enum class ShizukuAction(val label: String) { Download("Download"), Open("Open"), Allow("Allow") }

data class SetupRowState(
    val title: String,
    val ok: Boolean,
    val detail: String,
    val action: ShizukuAction? = null,
)

enum class SetupButton { Enabled, Disabled, Busy }

data class PhoneSetupState(
    /** Neither the assistant route nor Shizuku can change the IP. */
    val alert: Boolean,
    val subtitle: String,
    val rows: List<SetupRowState>,
    /** Null when there is nothing for the button to do. */
    val button: SetupButton?,
)

/** The card for these facts, or null when the phone is not a gateway phone. */
fun phoneSetupState(facts: PhoneSetupFacts): PhoneSetupState? {
    if (!facts.gatewayEnabled) return null
    val shizuku = facts.shizuku
    val running = shizuku is ShizukuStatus.Ready || shizuku is ShizukuStatus.NotAllowed
    val connected = facts.gateway as? GatewayStatus.Connected
    val assistantWorks = facts.assistant && !facts.assistantStarting
    val canChangeIp = assistantWorks || shizuku == ShizukuStatus.Ready
    val setUp = facts.assistant && facts.wifiStaysOn && facts.secureSettings &&
        facts.notifications && facts.battery

    // A failure is old news once the phone reports the step done.
    fun failure(step: SetupStep, done: Boolean): String? = facts.failures[step].takeUnless { done }

    val shizukuRow = SetupRowState(
        title = "Shizuku",
        ok = running || setUp,
        detail = when {
            running -> "Running"
            shizuku == ShizukuStatus.NotInstalled ->
                if (setUp) "Not installed, only needed for setup" else "Not installed"
            setUp -> "Off, only needed for setup"
            facts.allowedBefore && facts.restartedSinceShizuku -> "Stopped when the phone restarted"
            else -> "Not running"
        },
        action = when {
            running || setUp -> null
            shizuku == ShizukuStatus.NotInstalled -> ShizukuAction.Download
            else -> ShizukuAction.Open
        },
    )

    // Shizuku off says nothing about the permission, so show what it said last.
    val allowed = shizuku == ShizukuStatus.Ready || (!running && facts.allowedBefore)
    val refused = shizuku is ShizukuStatus.NotAllowed && shizuku.refused
    val permissionRow = SetupRowState(
        title = "Shizuku permission",
        ok = allowed,
        detail = when {
            allowed -> "Allowed"
            refused -> "Refused. Allow DataProxy in the Shizuku app."
            else -> "Choose \"Allow all the time\""
        },
        action = when {
            refused -> ShizukuAction.Open
            shizuku is ShizukuStatus.NotAllowed -> ShizukuAction.Allow
            else -> null
        },
    )

    val assistantFailure = failure(SetupStep.Assistant, facts.assistant)
    val ipRow = SetupRowState(
        title = "IP change",
        ok = assistantWorks,
        detail = when {
            assistantWorks -> "Works, also after a restart"
            facts.assistant -> "Android has not started the assistant yet"
            assistantFailure != null -> "Could not become the assistant app: $assistantFailure"
            canChangeIp -> "Works until the phone restarts"
            facts.wasAssistant -> "Off, DataProxy is no longer the assistant app"
            else -> "Not set up yet"
        },
    )

    val radiosFailure = failure(SetupStep.WifiRadios, facts.wifiStaysOn)
    val secureFailure = failure(SetupStep.SecureSettings, facts.secureSettings)
    val wifiRow = SetupRowState(
        title = "Wi-Fi during IP change",
        ok = facts.wifiStaysOn && secureFailure == null,
        detail = when {
            radiosFailure != null -> "Could not change it: $radiosFailure"
            secureFailure != null -> "DataProxy cannot repair this later: $secureFailure"
            facts.wifiStaysOn -> "Stays on"
            else -> "Turns off, the phone can lose the gateway"
        },
    )

    val gatewayRow = SetupRowState(
        title = "Gateway",
        ok = connected != null,
        detail = if (connected != null) "Connected as phone ${connected.phoneId}"
        else gatewayStatusText(facts.gateway, enabled = true, selfEnrolled = facts.selfEnrolled),
    )

    // The permission only matters while there is something left to set up.
    val rows = listOfNotNull(ipRow, shizukuRow, permissionRow.takeUnless { setUp }, wifiRow, gatewayRow)
    // Notifications and battery have their own cards below; a row here only
    // to say why setting one up failed.
    val failed = listOfNotNull(
        failure(SetupStep.Notifications, facts.notifications)
            ?.let { SetupRowState("Notifications", false, "Could not allow them: $it") },
        failure(SetupStep.Battery, facts.battery)
            ?.let { SetupRowState("Battery exemption", false, "Could not grant it: $it") },
    )

    val subtitle = when {
        setUp && !facts.assistantStarting && connected != null ->
            "Ready. Checked again every time the proxy starts."
        !canChangeIp && facts.allowedBefore ->
            if (connected != null) "Traffic works, but the IP cannot be changed."
            else "The IP cannot be changed."
        !running && !setUp -> "Start Shizuku once, then DataProxy does the rest."
        else -> "${rows.count { it.ok }} of ${rows.size} ready"
    }

    val button = when {
        facts.busy -> SetupButton.Busy
        !running || setUp -> null
        shizuku == ShizukuStatus.Ready -> SetupButton.Enabled
        else -> SetupButton.Disabled
    }

    return PhoneSetupState(alert = !canChangeIp, subtitle = subtitle, rows = rows + failed, button = button)
}
