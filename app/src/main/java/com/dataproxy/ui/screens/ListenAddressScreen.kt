package com.dataproxy.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dataproxy.network.GatewayStatus
import com.dataproxy.network.NetworkInterfaceLister
import com.dataproxy.service.ProxyService
import com.dataproxy.ui.components.Pill
import com.dataproxy.ui.components.StatusDot
import com.dataproxy.ui.theme.Accent
import com.dataproxy.ui.theme.Danger
import com.dataproxy.ui.theme.Info
import com.dataproxy.ui.theme.Warning
import com.dataproxy.ui.theme.OutlineSoft
import com.dataproxy.ui.theme.OutlineStrong
import com.dataproxy.ui.theme.SurfaceLow
import com.dataproxy.ui.theme.SurfaceMid
import com.dataproxy.ui.theme.TextMuted
import com.dataproxy.ui.theme.TextPrimary
import com.dataproxy.ui.theme.TextSecondary
import com.dataproxy.ui.viewmodel.MainViewModel

@Composable
fun ListenAddressScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val candidates by viewModel.interfaces.collectAsStateWithLifecycle()
    val bindAddress by viewModel.bindAddress.collectAsStateWithLifecycle()
    val port by viewModel.port.collectAsStateWithLifecycle()
    val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()
    val preferIpv6 by viewModel.preferIpv6.collectAsStateWithLifecycle()
    val gatewayEnabled by viewModel.gatewayEnabled.collectAsStateWithLifecycle()
    val gatewayUrl by viewModel.gatewayUrl.collectAsStateWithLifecycle()
    val gatewayToken by viewModel.gatewayToken.collectAsStateWithLifecycle()
    val gatewayStatus by viewModel.gatewayStatus.collectAsStateWithLifecycle()
    val gatewayManual by viewModel.gatewayManual.collectAsStateWithLifecycle()

    val canEdit = when (serviceState) {
        is ProxyService.State.Stopped, is ProxyService.State.Error -> true
        else -> false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
            .padding(top = 4.dp, bottom = 12.dp),
    ) {
        TopBar(
            title = "Listen address",
            onBack = onBack,
            action = {
                IconButton(onClick = { viewModel.refreshInterfaces() }, enabled = canEdit) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Refresh",
                        tint = if (canEdit) TextSecondary else TextMuted,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        )
        Spacer(Modifier.height(8.dp))
        if (!canEdit) {
            HintBanner(
                "Stop the proxy to change the listen address, port or gateway."
            )
            Spacer(Modifier.height(8.dp))
        }
        // One scrolling column: with the Gateway card below the port and
        // IPv6 rows, a fixed footer would leave the address list no room on
        // small screens.
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            candidates.forEach { cand ->
                AddressRow(
                    candidate = cand,
                    selected = cand.address == bindAddress,
                    enabled = canEdit,
                    onClick = { if (canEdit) viewModel.selectBindAddress(cand.address) },
                )
            }
            if (candidates.isEmpty()) {
                Text(
                    text = "No interfaces enumerated",
                    color = TextMuted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Spacer(Modifier.height(2.dp))
            PortField(
                port = port,
                enabled = canEdit,
                onChange = viewModel::selectPort,
            )
            Spacer(Modifier.height(2.dp))
            PreferIpv6Row(enabled = preferIpv6, onToggle = viewModel::setPreferIpv6)
            GatewayCard(
                enabled = gatewayEnabled,
                url = gatewayUrl,
                token = gatewayToken,
                status = gatewayStatus,
                editable = canEdit,
                onToggle = viewModel::setGatewayEnabled,
                onUrlChange = viewModel::setGatewayUrl,
                onTokenChange = viewModel::setGatewayToken,
                enrollAvailable = viewModel.gatewayEnrollAvailable,
                manual = gatewayManual,
                enrollName = viewModel.gatewayName,
                onManualChange = viewModel::setGatewayManual,
            )
        }
    }
}

/**
 * The call-in gateway: the phone dials out to it so a server can use this
 * proxy from behind NAT. Settings apply at proxy start, so they are locked
 * while it runs, like the listen address.
 */
@Composable
private fun GatewayCard(
    enabled: Boolean,
    url: String,
    token: String,
    status: GatewayStatus,
    editable: Boolean,
    onToggle: (Boolean) -> Unit,
    onUrlChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    /** An enroll key is compiled in: the token field gives way to self-enrollment. */
    enrollAvailable: Boolean = false,
    /** The user chose to type a token instead of self-enrolling. */
    manual: Boolean = false,
    enrollName: String = "",
    onManualChange: (Boolean) -> Unit = {},
) {
    var tokenVisible by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val selfEnrolled = enrollAvailable && !manual
    val (statusText, statusColor) = gatewayStatusLine(status, enabled, selfEnrolled)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceMid)
            .border(1.dp, OutlineSoft, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = editable) { onToggle(!enabled) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Gateway",
                    color = TextPrimary,
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(color = statusColor)
                    Spacer(Modifier.width(6.dp))
                    // Two lines at most: socket errors carry both endpoints
                    // and the timeout, which would otherwise push the fields
                    // down on every retry.
                    Text(
                        text = statusText,
                        color = TextSecondary,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                enabled = editable,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = SurfaceLow,
                    checkedTrackColor = Accent,
                    uncheckedThumbColor = TextSecondary,
                    uncheckedTrackColor = SurfaceLow,
                    uncheckedBorderColor = OutlineStrong,
                ),
            )
        }
        OutlinedTextField(
            value = url,
            onValueChange = { onUrlChange(it.trim()) },
            label = { Text("Gateway URL") },
            singleLine = true,
            enabled = editable,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            textStyle = gatewayFieldText(),
            colors = gatewayFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (selfEnrolled) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Self-enrolled as $enrollName",
                    color = TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { onManualChange(true) }, enabled = editable) {
                    Text("Use a token instead", style = MaterialTheme.typography.labelMedium)
                }
            }
        } else OutlinedTextField(
            value = token,
            onValueChange = { onTokenChange(it.trim()) },
            label = { Text("Token") },
            singleLine = true,
            enabled = editable,
            visualTransformation = if (tokenVisible) VisualTransformation.None
            else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                Row {
                    IconButton(
                        onClick = { clipboard.getText()?.text?.trim()?.let(onTokenChange) },
                        enabled = editable,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = "Paste token",
                            tint = if (editable) TextSecondary else TextMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = { tokenVisible = !tokenVisible }) {
                        Icon(
                            imageVector = if (tokenVisible) Icons.Rounded.VisibilityOff
                            else Icons.Rounded.Visibility,
                            contentDescription = if (tokenVisible) "Hide token" else "Show token",
                            tint = TextSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            },
            textStyle = gatewayFieldText(),
            colors = gatewayFieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )
        if (enrollAvailable && manual) {
            TextButton(onClick = { onManualChange(false) }, enabled = editable) {
                Text("Self-enroll instead", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** The status line under the Gateway title, and its dot colour. */
@Composable
private fun gatewayStatusLine(
    status: GatewayStatus,
    enabled: Boolean,
    selfEnrolled: Boolean,
): Pair<String, Color> = when (status) {
    GatewayStatus.Enrolling -> "Enrolling" to Info
    is GatewayStatus.EnrollRefused ->
        "Enrollment refused: ${status.reason}, retrying in ${status.retryMs / 1000} s" to Danger
    is GatewayStatus.Revoked ->
        "Revoked by the operator, retrying in ${status.retryMs / 1000} s" to Danger
    is GatewayStatus.Connected -> (
        if (selfEnrolled) "Enrolled as phone ${status.phoneId}, connected (${status.idle} idle)"
        else "Connected (phone ${status.phoneId}, ${status.idle} idle)"
    ) to Accent
    GatewayStatus.Off ->
        (if (enabled) "Off, starts with the proxy" else "Off") to TextMuted
    is GatewayStatus.Misconfigured -> "Not started: ${status.reason}" to Danger
    GatewayStatus.WaitingForWifi -> "Waiting for Wi-Fi" to Warning
    GatewayStatus.Connecting -> "Connecting" to Info
    is GatewayStatus.Refused -> "Refused: ${status.reason}" to Danger
    is GatewayStatus.Reconnecting -> "Reconnecting after error: ${status.error}" to Warning
}

@Composable
private fun gatewayFieldText() = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 14.sp,
    color = TextPrimary,
)

@Composable
private fun gatewayFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Accent,
    unfocusedBorderColor = OutlineStrong,
    disabledBorderColor = OutlineSoft,
    focusedLabelColor = Accent,
    unfocusedLabelColor = TextSecondary,
    disabledLabelColor = TextMuted,
    cursorColor = Accent,
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    disabledTextColor = TextMuted,
)

@Composable
private fun PreferIpv6Row(enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceMid)
            .border(1.dp, OutlineSoft, RoundedCornerShape(14.dp))
            .clickable { onToggle(!enabled) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Prefer IPv6",
                color = TextPrimary,
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (enabled) "IPv6 first, IPv4 as fallback" else "Resolved order (IPv4 first)",
                color = TextSecondary,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = SurfaceLow,
                checkedTrackColor = Accent,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = SurfaceLow,
                uncheckedBorderColor = OutlineStrong,
            ),
        )
    }
}

@Composable
internal fun TopBar(
    title: String,
    onBack: () -> Unit,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.Rounded.ArrowBack,
                contentDescription = "Back",
                tint = TextPrimary,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(6.dp))
        Text(
            text = title,
            color = TextPrimary,
            style = MaterialTheme.typography.titleLarge.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 18.sp,
            ),
            modifier = Modifier.weight(1f),
        )
        if (action != null) action()
    }
}

@Composable
internal fun HintBanner(message: String, alert: Boolean = false) {
    // Danger is a theme-independent constant: as a 1dp hairline on the light
    // theme's white surface it measures 2.77:1, under the 3:1 floor for
    // non-text, so a border alone is close to invisible in daylight. Washing
    // the surface with 10% Danger reads in both themes and still leaves the
    // text far above contrast minimums.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceLow)
            .then(if (alert) Modifier.background(Danger.copy(alpha = 0.10f)) else Modifier)
            .border(
                if (alert) 2.dp else 1.dp,
                if (alert) Danger else OutlineSoft,
                RoundedCornerShape(12.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            text = message,
            color = if (alert) TextPrimary else TextSecondary,
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
private fun AddressRow(
    candidate: NetworkInterfaceLister.Candidate,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Accent.copy(alpha = 0.08f) else SurfaceMid)
            .border(
                width = if (selected) 1.dp else 0.dp,
                color = if (selected) Accent else Color.Transparent,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = when {
            candidate.isWildcard -> Icons.Rounded.SettingsEthernet
            candidate.isWifi -> Icons.Rounded.Wifi
            else -> Icons.Rounded.Router
        }
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) Accent else TextSecondary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = candidate.address,
                color = TextPrimary,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    fontSize = 15.sp,
                ),
            )
            Text(
                text = candidate.label,
                color = TextSecondary,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (selected) Pill(text = "active", color = Accent)
    }
}

@Composable
private fun PortField(
    port: Int,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    var text by remember { mutableStateOf(port.toString()) }
    LaunchedEffect(port) { text = port.toString() }

    OutlinedTextField(
        value = text,
        onValueChange = { v ->
            text = v.filter { it.isDigit() }.take(5)
            text.toIntOrNull()?.takeIf { it in 1..65535 }?.let(onChange)
        },
        label = { Text("Port") },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            color = TextPrimary,
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Accent,
            unfocusedBorderColor = OutlineStrong,
            disabledBorderColor = OutlineSoft,
            focusedLabelColor = Accent,
            unfocusedLabelColor = TextSecondary,
            cursorColor = Accent,
            focusedTextColor = TextPrimary,
            unfocusedTextColor = TextPrimary,
            disabledTextColor = TextMuted,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}
