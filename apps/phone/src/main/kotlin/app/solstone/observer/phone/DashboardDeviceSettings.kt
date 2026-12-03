// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.solstone.core.i18n.phoneText

@Composable
internal fun DashboardDeviceSettings(lock: DashboardDeviceLock) {
    val label = phoneText("android.dashboard.switch")
    AlertDialog(
        onDismissRequest = lock::dismissSettings,
        title = { Text(phoneText("android.dashboard.title")) },
        text = {
            Column {
                when (lock.settingsUiMode) {
                    DashboardSettingsUiMode.TOGGLE -> {
                        Text(label)
                        Switch(checked = lock.enabled, onCheckedChange = { lock.toggle() },
                            modifier = Modifier.semantics { contentDescription = label })
                    }
                    DashboardSettingsUiMode.PAUSED -> PausedDeviceLock(lock)
                    DashboardSettingsUiMode.SETUP -> SetupDeviceLock(lock)
                }
                if (lock.failed) Text(phoneText("android.dashboard.cancelled"))
            }
        },
        confirmButton = {
            TextButton(onClick = lock::dismissSettings) { Text(phoneText("android.journal.close")) }
        },
    )
}

@Composable
private fun PausedDeviceLock(lock: DashboardDeviceLock) {
    Text(phoneText("android.dashboard.paused"))
    TextButton(onClick = lock::openSystemSettings) { Text(phoneText("android.dashboard.settings")) }
    TextButton(onClick = lock::disableWhenUnavailable) { Text(phoneText("android.dashboard.turnoff")) }
}

@Composable
private fun SetupDeviceLock(lock: DashboardDeviceLock) {
    Text(phoneText("android.dashboard.setup"))
    TextButton(onClick = lock::openSystemSettings) { Text(phoneText("android.dashboard.settings")) }
}

@Composable
internal fun DashboardCover(lock: DashboardDeviceLock) {
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
            Text(phoneText("android.dashboard.locked"))
            when (lock.settingsUiMode) {
                DashboardSettingsUiMode.TOGGLE -> {
                    if (lock.failed) Text(phoneText("android.dashboard.cancelled"))
                    Button(onClick = lock::unlock) { Text(phoneText("android.dashboard.unlock")) }
                }
                DashboardSettingsUiMode.PAUSED -> PausedDeviceLock(lock)
                DashboardSettingsUiMode.SETUP -> SetupDeviceLock(lock)
            }
        }
    }
}
