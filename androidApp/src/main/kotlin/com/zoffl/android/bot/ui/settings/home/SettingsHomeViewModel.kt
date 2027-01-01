package com.zoffl.android.bot.ui.settings.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.CoreAppEvent
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.stateful.backup.ProjectBackupState
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import com.zoffl.android.bot.stateful.settings.TelemetrySettingsState
import com.zoffl.android.bot.stateful.settings.backupConnectionOf
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface BackupSectionState {
    data object Loading : BackupSectionState
    data class Loaded(
        val hostSummary: UiText?,
        val backupSummary: UiText,
    ) : BackupSectionState
}

sealed interface ScheduleSummaryState {
    data object Loading : ScheduleSummaryState
    data object Unavailable : ScheduleSummaryState
    data class Ready(val activeCount: Int) : ScheduleSummaryState
}

sealed interface TelemetrySectionState {
    data object Loading : TelemetrySectionState
    data class Failed(val message: String) : TelemetrySectionState
    data class Loaded(
        val enabled: Boolean,
        val saving: Boolean = false,
        val error: String? = null,
    ) : TelemetrySectionState
}

data class ConnectionsSectionState(
    val defaultModelSummary: UiText? = null,
    val deviceConnected: Boolean = false,
)

data class SettingsHomeUiState(
    val connections: ConnectionsSectionState = ConnectionsSectionState(),
    val schedule: ScheduleSummaryState = ScheduleSummaryState.Loading,
    val backup: BackupSectionState = BackupSectionState.Loading,
    val telemetry: TelemetrySectionState = TelemetrySectionState.Loading,
    val backingUp: Boolean = false,
)

private fun findDisplayModelName(catalog: ProviderCatalog, ref: ModelRef): String {
    for (model in catalog.displayModels) {
        if (modelRefOf(model) == ref) return model.name
    }
    return ref.modelId
}

private fun findProviderName(catalog: ProviderCatalog, providerId: String): String {
    for ((id, name) in catalog.providers) {
        if (id == providerId) return name
    }
    return providerId
}

private fun defaultModelSummaryOf(provider: ProviderState): UiText? {
    val catalog = provider.catalog() ?: return null
    val ref = catalog.defaultModel ?: return null
    return UiText.Resource(R.string.common_pair_slash, listOf(findDisplayModelName(catalog, ref), findProviderName(catalog, ref.provider)))
}

private fun isDeviceConnected(device: DeviceState): Boolean =
    device is Readiness.Ready && device.state.connected

private fun backupFailureMessage(connection: BackupConnection?): UiText =
    if (connection != null && connection.host.isBlank()) {
        UiText.Resource(R.string.settings_home_backup_not_configured)
    } else {
        UiText.Resource(R.string.settings_home_backup_failed)
    }

private fun backupErrorOf(
    settings: BackupSettingsState,
    backup: ProjectBackupState,
    connection: BackupConnection?,
): UiText? = when {
    settings is BackupSettingsState.Failed -> UiText.Resource(R.string.backup_error_load)
    backup is ProjectBackupState.Failed -> backupFailureMessage(connection)
    else -> null
}

private fun backupNoticeOf(backup: ProjectBackupState): UiText? =
    if (backup is ProjectBackupState.Saved) UiText.Resource(R.string.settings_home_backup_saved, listOf(backup.fileName)) else null

private fun backupSummaryOf(
    settings: BackupSettingsState,
    backup: ProjectBackupState,
    connection: BackupConnection?,
): UiText = backupErrorOf(settings, backup, connection)
    ?: backupNoticeOf(backup)
    ?: UiText.Resource(R.string.settings_home_backup_summary_default)

private fun backupHostSummaryOf(connection: BackupConnection?): UiText? {
    if (connection == null) return null
    return if (connection.host.isBlank()) UiText.Resource(R.string.common_not_configured) else UiText.Literal(connection.host)
}

private fun backupSectionOf(
    settings: BackupSettingsState,
    backup: ProjectBackupState,
): BackupSectionState {
    if (settings is BackupSettingsState.Unloaded) return BackupSectionState.Loading
    val connection = backupConnectionOf(settings)
    return BackupSectionState.Loaded(
        hostSummary = backupHostSummaryOf(connection),
        backupSummary = backupSummaryOf(settings, backup, connection),
    )
}

private fun isActiveScheduledTask(task: ScheduledTask): Boolean =
    task.status == "running" || (task.status == "scheduled" && task.nextRunAt != null)

private fun scheduleSummaryOf(schedule: ScheduleState): ScheduleSummaryState = when (schedule) {
    ScheduleState.Loading -> ScheduleSummaryState.Loading
    is ScheduleState.Failed -> ScheduleSummaryState.Unavailable
    is ScheduleState.Ready -> ScheduleSummaryState.Ready(schedule.tasks.values.count(::isActiveScheduledTask))
}

private fun connectionsSectionOf(
    provider: ProviderState,
    device: DeviceState,
): ConnectionsSectionState = ConnectionsSectionState(
    defaultModelSummary = defaultModelSummaryOf(provider),
    deviceConnected = isDeviceConnected(device),
)

private fun telemetrySectionOf(telemetry: TelemetrySettingsState): TelemetrySectionState = when (telemetry) {
    TelemetrySettingsState.Unloaded -> TelemetrySectionState.Loading
    is TelemetrySettingsState.Failed -> TelemetrySectionState.Failed(telemetry.error)
    is TelemetrySettingsState.Loaded -> TelemetrySectionState.Loaded(
        enabled = telemetry.enabled,
        saving = telemetry.saving,
        error = telemetry.error,
    )
}

private fun settingsHomeState(
    connections: ConnectionsSectionState,
    settings: BackupSettingsState,
    backup: ProjectBackupState,
    schedule: ScheduleState,
    telemetry: TelemetrySettingsState,
): SettingsHomeUiState = SettingsHomeUiState(
    connections = connections,
    schedule = scheduleSummaryOf(schedule),
    backup = backupSectionOf(settings, backup),
    telemetry = telemetrySectionOf(telemetry),
    backingUp = backup is ProjectBackupState.Running,
)

class SettingsHomeViewModel(
    providers: ProviderModelsClient,
    device: AndroidDeviceControl,
    private val settings: BackupSettings,
    private val backup: ProjectBackup,
    private val schedules: ScheduleTasks,
    private val telemetry: TelemetrySettings,
    private val analytics: AppAnalytics,
) : ViewModel() {
    private val stateful: Stateful<SettingsHomeUiState> = stateful(
        scope = viewModelScope,
        initial = settingsHomeState(
            connectionsSectionOf(providers.state.value, device.state.value),
            settings.state.value,
            backup.state.value,
            schedules.state.value,
            telemetry.state.value,
        ),
        reduce = { it },
        combined = combine(
            combine(providers.state, device.state, ::connectionsSectionOf),
            settings.state,
            backup.state,
            schedules.state,
            telemetry.state,
            ::settingsHomeState,
        ),
    )
    val state: StateFlow<SettingsHomeUiState> = stateful.state

    init {
        if (settings.state.value is BackupSettingsState.Unloaded) {
            viewModelScope.launch { settings.load().handleFailure { } }
        }
        if (schedules.state.value is ScheduleState.Loading) {
            viewModelScope.launch { schedules.tasks().handleFailure { } }
        }
        if (telemetry.state.value !is TelemetrySettingsState.Loaded) {
            viewModelScope.launch { telemetry.load().handleFailure { log { it } } }
        }
    }

    suspend fun setTelemetryEnabled(enabled: Boolean): Result<Unit, String> =
        telemetry.setEnabled(enabled)

    suspend fun runBackup(): Result<String, String> = backup.run().also { result ->
        when (result) {
            is Result.Success -> analytics.log(CoreAppEvent.BackupFinished(true)).handleFailure { log { it } }
            is Result.Failure -> if (result.error != "A backup is already running.") {
                analytics.log(CoreAppEvent.BackupFinished(false)).handleFailure { log { it } }
            }
        }
    }
}
