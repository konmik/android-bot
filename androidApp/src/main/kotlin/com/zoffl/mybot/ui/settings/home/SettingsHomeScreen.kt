package com.zoffl.mybot.ui.settings.home

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import com.zoffl.mybot.ui.settings.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsCategory

@Composable
internal fun SettingsHomeScreen(onNavigate: (SettingsPage) -> Unit, onBackup: () -> Unit,
    service: AppStateService = koinInject(), model: SettingsHomeViewModel = viewModel { SettingsHomeViewModel(service) }) {
    val state by model.state.collectAsState()
    val catalog = state.settingsCatalog
    val defaultModelSummary = catalog?.defaultModel?.let { ref ->
        "${catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider}"
    }.orEmpty()
    val connected = state.deviceControlConnected
    val backupHost = state.settings.savedBackup?.host
    val enabled = state.settings.enabled
    SettingsCategory("Connections", home = true) {
        SettingsRow("Providers and models", defaultModelSummary, enabled, Icons.Default.AccountCircle, home = true) {
            onNavigate(SettingsPage.Providers)
        }
        SettingsRow("Device control", if (connected) "Connected" else "Disconnected", enabled, Icons.Default.Build,
            MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, home = true) {
            onNavigate(SettingsPage.DeviceControl)
        }
        SettingsRow("Screen unlock", "Screen PIN or password", enabled, Icons.Default.Settings, home = true) {
            onNavigate(SettingsPage.ScreenCredential)
        }
    }
    SettingsCategory("Backup", home = true) {
        SettingsRow("Connection", backupHost?.ifBlank { "Not configured" }.orEmpty(), enabled, Icons.Default.Settings,
            MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer, home = true) {
            onNavigate(SettingsPage.BackupConnection)
        }
        SettingsRow("Back up now", "Conversations and projects", enabled, Icons.Default.Refresh,
            MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, home = true, onClick = onBackup)
    }
    SettingsCategory("System", home = true) {
        SettingsRow("App information", "Version, RAM and disk usage", enabled, Icons.Default.Info, home = true) {
            onNavigate(SettingsPage.AppInformation)
        }
    }
}
