package com.zoffl.mybot.ui.settings.home

import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.device.DeviceState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class SettingsHomeUiState(
    val providers: ProviderState = Readiness.Loading, val device: DeviceState = Readiness.Loading,
    val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

private data class SettingsHomeLocalState(
    val backingUp: Boolean = false, val notice: String? = null, val failure: BackupFailure? = null,
)

private data class BackupFailure(val connection: BackupConnection?)

private fun settingsHomeState(provider: ProviderState, device: DeviceState,
    settings: BackupSettingsState, local: SettingsHomeLocalState) = SettingsHomeUiState(
    providers = provider, device = device, connection = settings.connection, backingUp = local.backingUp,
    notice = local.notice,
    error = when {
        settings.error != null -> "Could not load the backup settings."
        local.failure != null && local.failure.connection == settings.connection -> {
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
    private val local = MutableStateFlow(SettingsHomeLocalState())
    val state: StateFlow<SettingsHomeUiState> = combine(providers.state, device.state, settings.state, local, ::settingsHomeState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            settingsHomeState(providers.state.value, device.state.value, settings.state.value, local.value))
    private var ui: SettingsHomeLocalState
        get() = local.value
        set(value) { local.value = value }

    init {
        if (settings.state.value.connection == null) {
            viewModelScope.launch { settings.load().handleFailure { } }
        }
    }

    fun runBackup() {
        if (ui.backingUp) return
        val connection = settings.state.value.connection
        ui = SettingsHomeLocalState(backingUp = true)
        viewModelScope.launch {
            try {
                val saved = backup.run().getOrElse {
                    ui = ui.copy(failure = BackupFailure(connection))
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                ui = ui.copy(notice = "Backup saved as $saved.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ui = ui.copy(failure = BackupFailure(connection))
            } finally {
                ui = ui.copy(backingUp = false)
            }
        }
    }
}
