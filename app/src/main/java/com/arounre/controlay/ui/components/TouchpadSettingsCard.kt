package com.arounre.controlay.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arounre.controlay.ui.TouchpadUiState

/**
 * Opt-in DS4 touchpad relay settings. The switch stays disabled until Android reports a
 * touchpad-capable input device, and the card explains the foreground-only limitation and the
 * window-wide pointer capture side effect.
 */
@Composable
fun TouchpadSettingsCard(
    state: TouchpadUiState,
    onEnabledChange: (Boolean) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.TouchApp,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Relay DS4 touchpad",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = state.touchpadName ?: "No touchpad detected",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.isEnabled,
                    onCheckedChange = onEnabledChange,
                    enabled = state.isSupported || state.isEnabled
                )
            }

            Text(
                text = "The touchpad controls the game instead of the Android cursor while " +
                    "relaying. Only the touchpad click is sent, not finger position.",
                style = MaterialTheme.typography.bodySmall
            )

            if (!state.isSupported) {
                Text(
                    text = "Connect a controller whose touchpad Android exposes as a touchpad " +
                        "device (Android 12 or newer). Controllers that expose it as a mouse " +
                        "are not supported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else if (!state.isResolved) {
                Text(
                    text = "Touchpad mapping is ambiguous. Keep a single controller connected, " +
                        "or one whose vendor/product matches its touchpad.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            if (state.hasMouse) {
                Text(
                    text = "Warning: pointer capture is window-wide, so a connected mouse is " +
                        "also captured while relaying. Mouse events are ignored for the " +
                        "touchpad click.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Text(
                text = "Foreground only: touchpad relay stops when the app loses focus or the " +
                    "screen turns off.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (state.isEnabled) {
                Text(
                    text = if (state.isCaptureActive) {
                        "Touchpad capture active."
                    } else {
                        "Touchpad capture inactive (relay stopped, app not focused, or capture " +
                            "unavailable)."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
