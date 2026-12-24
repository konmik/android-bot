package com.zoffl.android.bot.ui.settings.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.service.analytics.AnalyticsTracker
import com.zoffl.android.bot.stateful.backup.BackupRunError
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.stateful.backup.ProjectBackupState
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.backupConnectionOf
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.handleFailure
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

data class SettingsHomeUiState(
    val defaultModelSummary: UiText? = null,
    val deviceConnected: Boolean = false,
    val backingUp: Boolean = false,
    val backup: BackupSectionState = BackupSectionState.Loading,
)

private fun findDisplayModelName(catalog: ProviderCatalog, ref: ModelRef): String {
    for (model in catalog.displayModels) {
        if (modelRefOf(model) == ref) return model.name
    }
    return ref.modelId
}

private fun findProviderName(catalog: ProviderCatalog, providerId: String): String {
    for (provider in catalog.providers) {
        if (provider.id == providerId) return provider.name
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

private fun settingsHomeState(
    provider: ProviderState,
    device: DeviceState,
    settings: BackupSettingsState,
    backup: ProjectBackupState,
): SettingsHomeUiState = SettingsHomeUiState(
    defaultModelSummary = defaultModelSummaryOf(provider),
    deviceConnected = isDeviceConnected(device),
    backingUp = backup is ProjectBackupState.Running,
    backup = backupSectionOf(settings, backup),
)

class SettingsHomeViewModel(
    providers: ProviderModelsClient,
    device: AndroidDeviceControl,
    private val settings: BackupSettings,
    private val backup: ProjectBackup,
    private val analytics: AnalyticsTracker,
) : ViewModel() {
    private val stateful: Stateful<SettingsHomeUiState> = stateful(
        scope = viewModelScope,
        initial = settingsHomeState(providers.state.value, device.state.value, settings.state.value, backup.state.value),
        reduce = { it },
        combined = combine(providers.state, device.state, settings.state, backup.state, ::settingsHomeState),
    )
    val state: StateFlow<SettingsHomeUiState> = stateful.state

    init {
        if (settings.state.value is BackupSettingsState.Unloaded) {
            viewModelScope.launch { settings.load().handleFailure { } }
        }
    }

    suspend fun runBackup(): Result<String, String> = when (val result = backup.run()) {
        is Result.Success -> {
            analytics.trackBackupFinished(true)
            result
        }
        is Result.Failure -> handleBackupFailure(result.error)
    }

    private fun handleBackupFailure(error: BackupRunError): Result<String, String> = when (error) {
        BackupRunError.AlreadyRunning -> Result.Failure("A backup is already running.")
        is BackupRunError.Failed -> {
            analytics.trackBackupFinished(false)
            Result.Failure(error.message)
        }
    }
}
