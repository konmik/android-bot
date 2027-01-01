package com.zoffl.android.bot.ui.settings.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import com.zoffl.android.bot.ui.settings.components.SettingsSwitchRow
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun SettingsHomeScreen(
    onNavigate: (SettingsDestination) -> Unit,
    model: SettingsHomeViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var launchingBackup by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val backingUp = state.backingUp
    val enabled = !backingUp
    val loadedBackup = state.backup as? BackupSectionState.Loaded

    SettingsPage(SettingsDestination.Home(), backEnabled = enabled, loading = backingUp, loadingLabel = stringResource(R.string.settings_home_backing_up)) {
        BackHandler(enabled = backingUp) { }
        SettingsCategory(stringResource(R.string.settings_home_category_connections), home = true) {
            SettingsRow(
                stringResource(R.string.settings_providers_title),
                state.connections.defaultModelSummary?.asString().orEmpty(),
                enabled,
                ImageVector.vectorResource(R.drawable.ic_provider_ai),
                home = true,
            ) {
                onNavigate(SettingsDestination.Providers())
            }
            SettingsRow(
                stringResource(R.string.settings_device_control_title),
                stringResource(if (state.connections.deviceConnected) R.string.common_connected else R.string.common_disconnected),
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
        SettingsCategory(stringResource(R.string.settings_home_category_automation), home = true) {
            SettingsRow(
                stringResource(R.string.settings_schedule_title),
                scheduleSummaryText(state.schedule),
                enabled,
                ImageVector.vectorResource(R.drawable.ic_schedule),
                home = true,
            ) {
                onNavigate(SettingsDestination.Schedule())
            }
        }
        SettingsCategory(stringResource(R.string.settings_home_category_backup), home = true, loading = loadedBackup == null) {
            BackupCategoryRows(
                loadedBackup = loadedBackup,
                enabled = enabled,
                launchingBackup = launchingBackup,
                onConnectionClick = { onNavigate(SettingsDestination.BackupConnection()) },
                onBackupNow = {
                    if (!launchingBackup) {
                        launchingBackup = true
                        scope.launch {
                            try {
                                model.runBackup()
                            } finally {
                                launchingBackup = false
                            }
                        }
                    }
                },
            )
        }
        SystemCategory(
            telemetry = state.telemetry,
            enabled = enabled,
            onNavigate = onNavigate,
            onToggleTelemetry = { collectionEnabled ->
                scope.launch { model.setTelemetryEnabled(collectionEnabled).handleFailure { } }
            },
        )
    }
}

private fun isTelemetryChecked(telemetry: TelemetrySectionState): Boolean =
    telemetry is TelemetrySectionState.Loaded && telemetry.enabled

private fun isTelemetryEnabled(enabled: Boolean, telemetry: TelemetrySectionState): Boolean =
    enabled && telemetry is TelemetrySectionState.Loaded && !telemetry.saving

private fun telemetryErrorOf(telemetry: TelemetrySectionState): String? = when (telemetry) {
    TelemetrySectionState.Loading -> null
    is TelemetrySectionState.Failed -> telemetry.message
    is TelemetrySectionState.Loaded -> telemetry.error
}

@Composable
private fun SystemCategory(
    telemetry: TelemetrySectionState,
    enabled: Boolean,
    onNavigate: (SettingsDestination) -> Unit,
    onToggleTelemetry: (Boolean) -> Unit,
) {
    SettingsCategory(
        stringResource(R.string.settings_home_category_system),
        home = true,
        loading = telemetry is TelemetrySectionState.Loading,
    ) {
        SettingsRow(
            stringResource(R.string.settings_app_information_title),
            stringResource(R.string.settings_home_app_info_summary),
            enabled,
            Icons.Outlined.Info,
            home = true,
        ) {
            onNavigate(SettingsDestination.AppInformation())
        }
        SettingsSwitchRow(
            title = stringResource(R.string.settings_home_analytics_title),
            summary = stringResource(R.string.settings_home_analytics_summary),
            checked = isTelemetryChecked(telemetry),
            enabled = isTelemetryEnabled(enabled, telemetry),
            icon = ImageVector.vectorResource(R.drawable.ic_analytics),
            home = true,
            onCheckedChange = onToggleTelemetry,
        )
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
    TelemetryErrorText(telemetryErrorOf(telemetry))
}

@Composable
private fun TelemetryErrorText(error: String?) {
    if (error == null) return
    Text(
        error,
        modifier = Modifier.padding(horizontal = 16.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
private fun BackupCategoryRows(
    loadedBackup: BackupSectionState.Loaded?,
    enabled: Boolean,
    launchingBackup: Boolean,
    onConnectionClick: () -> Unit,
    onBackupNow: () -> Unit,
) {
    SettingsRow(
        stringResource(R.string.settings_connection_title),
        backupHostSummaryText(loadedBackup),
        enabled,
        Icons.Outlined.Settings,
        home = true,
        onClick = onConnectionClick,
    )
    SettingsRow(
        stringResource(R.string.settings_home_back_up_now),
        backupStatusSummaryText(loadedBackup),
        enabled && loadedBackup != null && !launchingBackup,
        Icons.Outlined.Refresh,
        home = true,
        onClick = onBackupNow,
    )
}

@Composable
private fun backupHostSummaryText(loadedBackup: BackupSectionState.Loaded?): String =
    loadedBackup?.hostSummary?.asString().orEmpty()

@Composable
private fun backupStatusSummaryText(loadedBackup: BackupSectionState.Loaded?): String =
    loadedBackup?.backupSummary?.asString() ?: stringResource(R.string.settings_home_backup_summary_default)

@Composable
private fun scheduleSummaryText(schedule: ScheduleSummaryState): String = when (schedule) {
    ScheduleSummaryState.Loading -> ""
    ScheduleSummaryState.Unavailable -> stringResource(R.string.settings_home_schedule_unavailable)
    is ScheduleSummaryState.Ready -> if (schedule.activeCount == 0) {
        stringResource(R.string.settings_home_schedule_empty)
    } else {
        pluralStringResource(R.plurals.settings_home_schedule_active, schedule.activeCount, schedule.activeCount)
    }
}
