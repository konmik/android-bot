package com.zoffl.mybot.ui.settings.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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

private fun settingsHomeState(
    provider: ProviderState,
    device: DeviceState,
    settings: BackupSettingsState,
    backup: ProjectBackupState,
): SettingsHomeUiState {
    val catalog = when (provider) {
        is Readiness.Ready -> provider.state.catalog
        is Readiness.Partial -> provider.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val defaultModelSummary = catalog?.defaultModel?.let { ref ->
        "${catalog.displayModels.firstOrNull { modelRefOf(it) == ref }?.name ?: ref.modelId} / " +
            (catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider)
    }.orEmpty()
    val connected = device is Readiness.Ready && device.state.connected
    val connection = backupConnectionOf(settings)
    val notice = (backup as? ProjectBackupState.Saved)?.let { "Backup saved as ${it.fileName}." }
    val error = when {
        settings is BackupSettingsState.Failed -> "Could not load the backup settings."
        backup is ProjectBackupState.Failed && backup.connection == connection -> {
            if (connection?.host?.isBlank() == true) "Open Connection to set up backups."
            else "Could not complete the backup. Check the saved connection and try again."
        }
        else -> null
    }
    val backupRow = if (settings is BackupSettingsState.Unloaded) {
        BackupRowState.Loading
    } else {
        BackupRowState.Ready(
            hostSummary = connection?.host?.ifBlank { "Not configured" }.orEmpty(),
            backupSummary = error ?: notice ?: "Conversations and projects",
            canRun = connection != null || settings is BackupSettingsState.Failed,
        )
    }
    return SettingsHomeUiState(
        defaultModelSummary = defaultModelSummary,
        deviceConnected = connected,
        backingUp = backup is ProjectBackupState.Running,
        backup = backupRow,
    )
}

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
