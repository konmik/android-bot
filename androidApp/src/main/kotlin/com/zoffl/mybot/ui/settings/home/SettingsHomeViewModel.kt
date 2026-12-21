package com.zoffl.mybot.ui.settings.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.backup.ProjectBackup
import com.zoffl.mybot.stateful.backup.ProjectBackupState
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.backupConnectionOf
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface BackupRowState {
    data object Loading : BackupRowState
    data class Ready(val hostSummary: String, val backupSummary: String, val canRun: Boolean) : BackupRowState
}

data class SettingsHomeUiState(
    val defaultModelSummary: String = "",
    val deviceConnected: Boolean = false,
    val backingUp: Boolean = false,
    val backup: BackupRowState = BackupRowState.Loading,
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

private fun defaultModelSummaryOf(provider: ProviderState): String {
    val catalog = provider.catalog() ?: return ""
    val ref = catalog.defaultModel ?: return ""
    return "${findDisplayModelName(catalog, ref)} / ${findProviderName(catalog, ref.provider)}"
}

private fun isDeviceConnected(device: DeviceState): Boolean =
    device is Readiness.Ready && device.state.connected

private fun backupFailureMessage(connection: BackupConnection?): String =
    if (connection != null && connection.host.isBlank()) {
        "Open Connection to set up backups."
    } else {
        "Could not complete the backup. Check the saved connection and try again."
    }

private fun backupErrorOf(
    settings: BackupSettingsState,
    backup: ProjectBackupState,
    connection: BackupConnection?,
): String? = when {
    settings is BackupSettingsState.Failed -> "Could not load the backup settings."
    backup is ProjectBackupState.Failed && backup.connection == connection -> backupFailureMessage(connection)
    else -> null
}

private fun backupNoticeOf(backup: ProjectBackupState): String? =
    if (backup is ProjectBackupState.Saved) "Backup saved as ${backup.fileName}." else null

private fun backupSummaryOf(
    settings: BackupSettingsState,
    backup: ProjectBackupState,
    connection: BackupConnection?,
): String = backupErrorOf(settings, backup, connection)
    ?: backupNoticeOf(backup)
    ?: "Conversations and projects"

private fun backupHostSummaryOf(connection: BackupConnection?): String {
    if (connection == null) return ""
    return if (connection.host.isBlank()) "Not configured" else connection.host
}

private fun backupRowOf(
    settings: BackupSettingsState,
    backup: ProjectBackupState,
): BackupRowState {
    if (settings is BackupSettingsState.Unloaded) return BackupRowState.Loading
    val connection = backupConnectionOf(settings)
    return BackupRowState.Ready(
        hostSummary = backupHostSummaryOf(connection),
        backupSummary = backupSummaryOf(settings, backup, connection),
        canRun = connection != null || settings is BackupSettingsState.Failed,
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
    backup = backupRowOf(settings, backup),
)

class SettingsHomeViewModel(
    providers: ProviderModelsClient,
    device: AndroidDeviceControl,
    private val settings: BackupSettings,
    private val backup: ProjectBackup,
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

    suspend fun runBackup(): Result<String, String> = backup.run()
}
