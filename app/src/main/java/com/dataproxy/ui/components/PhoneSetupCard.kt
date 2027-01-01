package com.dataproxy.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PhonelinkSetup
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dataproxy.ui.theme.Accent
import com.dataproxy.ui.theme.OutlineSoft
import com.dataproxy.ui.theme.SurfaceLow
import com.dataproxy.ui.theme.TextMuted
import com.dataproxy.ui.theme.TextPrimary
import com.dataproxy.ui.theme.TextSecondary
import com.dataproxy.ui.theme.Warning

/**
 * The top card of the Anti-Kill screen on a gateway phone: what is ready, what
 * is missing and the one button that fixes it. See [phoneSetupState].
 */
@Composable
fun PhoneSetupCard(
    state: PhoneSetupState,
    onShizukuAction: (ShizukuAction) -> Unit,
    onSetUp: () -> Unit,
) {
    val tone = if (state.alert) Warning else Accent
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(SurfaceLow)
            .border(
                1.dp,
                if (state.alert) Warning.copy(alpha = 0.55f) else OutlineSoft,
                RoundedCornerShape(20.dp),
            )
            .padding(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(tone.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.PhonelinkSetup, null, tint = tone, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Gateway phone", style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                Spacer(Modifier.height(2.dp))
                Text(state.subtitle, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            }
        }
        Spacer(Modifier.height(12.dp))
        state.rows.forEach { row -> SetupRow(row, onShizukuAction) }
        state.button?.let { button ->
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onSetUp,
                enabled = button == SetupButton.Enabled,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (button == SetupButton.Busy) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = Accent, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    if (button == SetupButton.Busy) "Setting up" else "Set up this phone",
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Makes DataProxy the assistant app instead of Google. Also grants notifications and the battery exemption below.",
                style = MaterialTheme.typography.bodyMedium, color = TextMuted,
            )
        }
    }
}

@Composable
private fun SetupRow(row: SetupRowState, onShizukuAction: (ShizukuAction) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 46.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (row.ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            null,
            tint = if (row.ok) Accent else Warning,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(row.title, style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Text(row.detail, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        }
        row.action?.let { action ->
            TextButton(onClick = { onShizukuAction(action) }) {
                Text(action.label, color = Accent, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
