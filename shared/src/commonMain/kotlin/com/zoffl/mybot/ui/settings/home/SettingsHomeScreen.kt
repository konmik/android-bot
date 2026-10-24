package com.zoffl.mybot.ui.settings.home

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.zoffl.mybot.ui.settings.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsDivider
import com.zoffl.mybot.ui.settings.components.SettingsGroup
import com.zoffl.mybot.ui.settings.components.SettingsRow

@Composable
internal fun SettingsHomeScreen(providerSummary: String, connected: Boolean, backupHost: String,
    enabled: Boolean, onNavigate: (SettingsPage) -> Unit, onBackup: () -> Unit) {
    Text("Connections", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SettingsGroup {
        SettingsRow("Providers and models", providerSummary, enabled) {
            onNavigate(SettingsPage.Providers)
        }
        SettingsDivider()
        SettingsRow("Device control", if (connected) "Connected" else "Disconnected", enabled, Icons.Default.Build) {
            onNavigate(SettingsPage.DeviceControl)
        }
    }
    Text("Backup", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SettingsGroup {
        SettingsRow("Connection", backupHost.ifBlank { "Not configured" }, enabled, Icons.Default.Refresh) {
            onNavigate(SettingsPage.BackupConnection)
        }
        SettingsDivider()
        SettingsRow("Back up now", "Conversations and projects", enabled, Icons.Default.Refresh,
            showChevron = false, onClick = onBackup)
    }
}
