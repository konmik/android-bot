package com.zoffl.mybot.ui.settings.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.stateful.backup.ProjectBackup
import com.zoffl.mybot.stateful.backup.ProjectBackupState
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsHomeUiState(
    val providers: ProviderState = Readiness.Loading, val device: DeviceState = Readiness.Loading,
    val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

private fun settingsHomeState(
    provider: ProviderState,
    device: DeviceState,
    settings: BackupSettingsState,
    backup: ProjectBackupState,
) = SettingsHomeUiState(
    providers = provider,
    device = device,
    connection = settings.connection,
    backingUp = backup is ProjectBackupState.Running,
    notice = (backup as? ProjectBackupState.Saved)?.let { "Backup saved as ${it.fileName}." },
    error = when {
        settings.error != null -> "Could not load the backup settings."
        backup is ProjectBackupState.Failed && backup.connection == settings.connection -> {
            if (settings.connection?.host?.isBlank() == true) "Open Connection to set up backups."
            else "Could not complete the backup. Check the saved connection and try again."
        }
        else -> null
    },
    loading = settings.connection == null && settings.error == null,
)

class SettingsHomeViewModel(
    providers: ProviderModelsClient,
    device: AndroidDeviceControl,
    private val settings: BackupSettings,
    private val backup: ProjectBackup,
) : ViewModel() {
    val state: StateFlow<SettingsHomeUiState> = combine(providers.state, device.state, settings.state, backup.state, ::settingsHomeState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            settingsHomeState(providers.state.value, device.state.value, settings.state.value, backup.state.value))

    init {
        if (settings.state.value.connection == null) {
            viewModelScope.launch { settings.load().handleFailure { } }
        }
    }

    fun runBackup() {
        viewModelScope.launch { backup.run().handleFailure { } }
    }
}
