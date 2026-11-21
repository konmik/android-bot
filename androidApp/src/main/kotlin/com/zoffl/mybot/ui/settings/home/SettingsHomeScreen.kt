package com.zoffl.mybot.ui.settings.home

import androidx.compose.runtime.getValue
import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.runtime.collectAsState

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import androidx.activity.compose.BackHandler
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.zoffl.mybot.R

@Composable
fun SettingsHomeScreen(onNavigate: (SettingsDestination) -> Unit,
    model: SettingsHomeViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    SettingsPage(SettingsDestination.Home(), backEnabled = !state.backingUp, loading = state.backingUp) {
        val catalog = when (val source = state.providers) {
            is Readiness.Ready -> source.state.catalog
            is Readiness.Partial -> source.state.catalog
            Readiness.Loading, Readiness.NotSetUp -> null
        }
        BackHandler(enabled = state.backingUp) { }
        val defaultModelSummary = catalog?.defaultModel?.let { ref ->
            "${catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider}"
        }.orEmpty()
        val connected = when (val device = state.device) {
            is Readiness.Ready -> device.state.connected
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> false
        }
        val backupHost = state.connection?.host
        val enabled = !state.backingUp
        SettingsCategory("Connections", home = true) {
            SettingsRow("Providers and models", defaultModelSummary, enabled, ImageVector.vectorResource(R.drawable.ic_provider_ai), home = true) {
                onNavigate(SettingsDestination.Providers())
            }
            SettingsRow("Device control", if (connected) "Connected" else "Disconnected", enabled, Icons.Outlined.Build, home = true) {
                onNavigate(SettingsDestination.DeviceControl())
            }
            SettingsRow("Web search", "Search engines and API keys", enabled, ImageVector.vectorResource(R.drawable.ic_search_engine), home = true) {
                onNavigate(SettingsDestination.Search())
            }
            SettingsRow("Screen unlock", "Screen PIN or password", enabled, Icons.Outlined.Lock, home = true) {
                onNavigate(SettingsDestination.ScreenCredential())
            }
        }
        SettingsCategory("Backup", home = true, loading = state.loading) {
            SettingsRow("Connection", backupHost?.ifBlank { "Not configured" }.orEmpty(), enabled, Icons.Outlined.Settings, home = true) {
                onNavigate(SettingsDestination.BackupConnection())
            }
            SettingsRow("Back up now", "Conversations and projects", enabled && (!state.loading || state.connection != null), Icons.Outlined.Refresh,
                home = true, onClick = model::runBackup)
        }
        SettingsCategory("System", home = true) {
            SettingsRow("App information", "Version, RAM and disk usage", enabled, Icons.Outlined.Info, home = true) {
                onNavigate(SettingsDestination.AppInformation())
            }
        }
        state.notice?.let { Text(it) }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

    }
}
