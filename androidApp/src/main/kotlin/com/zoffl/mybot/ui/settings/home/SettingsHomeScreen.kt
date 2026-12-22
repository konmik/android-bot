package com.zoffl.mybot.ui.settings.home

import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private fun backupHostSummary(backupReady: BackupRowState.Ready?): String =
    if (backupReady == null) "" else backupReady.hostSummary

private fun backupRunSummary(backupReady: BackupRowState.Ready?): String =
    if (backupReady == null) "Conversations and projects" else backupReady.backupSummary

private fun canRunBackupNow(enabled: Boolean, backupReady: BackupRowState.Ready?): Boolean =
    if (enabled) isBackupReadyToRun(backupReady) else false

private fun isBackupReadyToRun(backupReady: BackupRowState.Ready?): Boolean =
    if (backupReady == null) false else backupReady.canRun

@Composable
fun SettingsHomeScreen(
    onNavigate: (SettingsDestination) -> Unit,
    model: SettingsHomeViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var runningBackup by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val backingUp = state.backingUp || runningBackup
    val enabled = !backingUp

    SettingsPage(SettingsDestination.Home(), backEnabled = enabled, loading = backingUp, loadingLabel = "Backing up") {
        BackHandler(enabled = backingUp) { }
        SettingsCategory("Connections", home = true) {
            SettingsRow("Providers and models", state.defaultModelSummary, enabled, ImageVector.vectorResource(R.drawable.ic_provider_ai), home = true) {
                onNavigate(SettingsDestination.Providers())
            }
            SettingsRow("Device control", if (state.deviceConnected) "Connected" else "Disconnected", enabled, Icons.Outlined.Build, home = true) {
                onNavigate(SettingsDestination.DeviceControl())
            }
            SettingsRow("Web search", "Search engines and API keys", enabled, ImageVector.vectorResource(R.drawable.ic_search_engine), home = true) {
                onNavigate(SettingsDestination.Search())
            }
            SettingsRow("Screen unlock", "Screen PIN or password", enabled, Icons.Outlined.Lock, home = true) {
                onNavigate(SettingsDestination.ScreenCredential())
            }
        }
        val backupReady = state.backup as? BackupRowState.Ready
        SettingsCategory("Backup", home = true, loading = state.backup is BackupRowState.Loading) {
            SettingsRow("Connection", backupHostSummary(backupReady), enabled, Icons.Outlined.Settings, home = true) {
                onNavigate(SettingsDestination.BackupConnection())
            }
            SettingsRow(
                "Back up now",
                backupRunSummary(backupReady),
                canRunBackupNow(enabled, backupReady),
                Icons.Outlined.Refresh,
                home = true,
            ) {
                if (!enabled) return@SettingsRow
                runningBackup = true
                scope.launch {
                    try {
                        model.runBackup()
                    } finally {
                        runningBackup = false
                    }
                }
            }
        }
        SettingsCategory("System", home = true) {
            SettingsRow("App information", "Version, RAM and disk usage", enabled, Icons.Outlined.Info, home = true) {
                onNavigate(SettingsDestination.AppInformation())
            }
            SettingsRow("Open-source licenses", "Third-party software notices", enabled, ImageVector.vectorResource(R.drawable.ic_licenses), home = true) {
                onNavigate(SettingsDestination.Licenses())
            }
        }
    }
}
