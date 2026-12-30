package com.dataproxy.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.dataproxy.network.GatewayStatus
import com.dataproxy.ui.theme.Accent
import com.dataproxy.ui.theme.Danger
import com.dataproxy.ui.theme.Info
import com.dataproxy.ui.theme.TextMuted
import com.dataproxy.ui.theme.Warning

/** How the gateway's state reads, on the Listen screen and the Gateway phone card. */
fun gatewayStatusText(
    status: GatewayStatus,
    enabled: Boolean,
    selfEnrolled: Boolean,
): String = when (status) {
    GatewayStatus.Enrolling -> "Enrolling"
    is GatewayStatus.EnrollRefused ->
        "Enrollment refused: ${status.reason}, retrying in ${status.retryMs / 1000} s"
    is GatewayStatus.Revoked -> "Revoked by the operator, retrying in ${status.retryMs / 1000} s"
    is GatewayStatus.Connected ->
        if (selfEnrolled) "Enrolled as phone ${status.phoneId}, connected (${status.idle} idle)"
        else "Connected (phone ${status.phoneId}, ${status.idle} idle)"
    GatewayStatus.Off -> if (enabled) "Off, starts with the proxy" else "Off"
    is GatewayStatus.Misconfigured -> "Not started: ${status.reason}"
    GatewayStatus.WaitingForWifi -> "Waiting for Wi-Fi"
    GatewayStatus.Connecting -> "Connecting"
    is GatewayStatus.Refused -> "Refused: ${status.reason}"
    is GatewayStatus.Reconnecting -> "Reconnecting after error: ${status.error}"
}

/** The status line under the Gateway title, and its dot colour. */
@Composable
fun gatewayStatusLine(
    status: GatewayStatus,
    enabled: Boolean,
    selfEnrolled: Boolean,
): Pair<String, Color> = gatewayStatusText(status, enabled, selfEnrolled) to when (status) {
    GatewayStatus.Enrolling, GatewayStatus.Connecting -> Info
    is GatewayStatus.EnrollRefused, is GatewayStatus.Revoked,
    is GatewayStatus.Misconfigured, is GatewayStatus.Refused -> Danger
    is GatewayStatus.Connected -> Accent
    GatewayStatus.Off -> TextMuted
    GatewayStatus.WaitingForWifi, is GatewayStatus.Reconnecting -> Warning
}
