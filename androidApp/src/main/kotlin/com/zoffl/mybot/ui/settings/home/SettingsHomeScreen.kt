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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
private fun backupHostSummary(backupReady: BackupRowState.Ready?): String =
    backupReady?.hostSummary?.asString().orEmpty()

@Composable
private fun backupRunSummary(backupReady: BackupRowState.Ready?): String =
    backupReady?.backupSummary?.asString() ?: stringResource(R.string.settings_home_backup_summary_default)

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

    SettingsPage(SettingsDestination.Home(), backEnabled = enabled, loading = backingUp, loadingLabel = stringResource(R.string.settings_home_backing_up)) {
        BackHandler(enabled = backingUp) { }
        SettingsCategory(stringResource(R.string.settings_home_category_connections), home = true) {
            SettingsRow(
                stringResource(R.string.settings_providers_title),
                state.defaultModelSummary?.asString().orEmpty(),
                enabled,
                ImageVector.vectorResource(R.drawable.ic_provider_ai),
                home = true,
            ) {
                onNavigate(SettingsDestination.Providers())
            }
            SettingsRow(
                stringResource(R.string.settings_device_control_title),
                stringResource(if (state.deviceConnected) R.string.common_connected else R.string.common_disconnected),
                enabled,
                Icons.Outlined.Build,
                home = true,
            ) {
                onNavigate(SettingsDestination.DeviceControl())
            }
            SettingsRow(
                stringResource(R.string.settings_web_search_title),
                stringResource(R.string.settings_home_web_search_summary),
                enabled,
                ImageVector.vectorResource(R.drawable.ic_search_engine),
                home = true,
            ) {
                onNavigate(SettingsDestination.Search())
            }
            SettingsRow(
                stringResource(R.string.settings_screen_unlock_title),
                stringResource(R.string.settings_home_screen_unlock_summary),
                enabled,
                Icons.Outlined.Lock,
                home = true,
            ) {
                onNavigate(SettingsDestination.ScreenCredential())
            }
        }
        val backupReady = state.backup as? BackupRowState.Ready
        SettingsCategory(stringResource(R.string.settings_home_category_backup), home = true, loading = state.backup is BackupRowState.Loading) {
            SettingsRow(stringResource(R.string.settings_connection_title), backupHostSummary(backupReady), enabled, Icons.Outlined.Settings, home = true) {
                onNavigate(SettingsDestination.BackupConnection())
            }
            SettingsRow(
                stringResource(R.string.settings_home_back_up_now),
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
        SettingsCategory(stringResource(R.string.settings_home_category_system), home = true) {
            SettingsRow(
                stringResource(R.string.settings_app_information_title),
                stringResource(R.string.settings_home_app_info_summary),
                enabled,
                Icons.Outlined.Info,
                home = true,
            ) {
                onNavigate(SettingsDestination.AppInformation())
            }
            SettingsRow(
                stringResource(R.string.settings_data_policy_title),
                stringResource(R.string.settings_home_data_policy_summary),
                enabled,
                ImageVector.vectorResource(R.drawable.ic_data_policy),
                home = true,
            ) {
                onNavigate(SettingsDestination.DataPolicy())
            }
            SettingsRow(
                stringResource(R.string.settings_licenses_title),
                stringResource(R.string.settings_home_licenses_summary),
                enabled,
                ImageVector.vectorResource(R.drawable.ic_licenses),
                home = true,
            ) {
                onNavigate(SettingsDestination.Licenses())
            }
        }
    }
}
