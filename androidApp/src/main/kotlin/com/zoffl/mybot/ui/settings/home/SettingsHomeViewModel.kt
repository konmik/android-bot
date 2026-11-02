package com.zoffl.mybot.ui.settings.home

import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.utils.restartableLoadOperation

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.ProjectChats
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.chat.ChatPhase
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
    val providers: ProviderState = Readiness.Loading, val device: DeviceState = Readiness.Loading, val actionsRunning: Boolean = false,
    val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

private data class SettingsHomeLocalState(
    val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

private fun settingsHomeState(provider: ProviderState, device: DeviceState, sessions: ProjectChatsState,
    local: SettingsHomeLocalState) = SettingsHomeUiState(provider, device,
    sessions.chat.phase == ChatPhase.Starting || sessions.chat.phase == ChatPhase.Responding,
    local.connection, local.backingUp, local.notice, local.error, local.loading)

class SettingsHomeViewModel(
    providers: ProviderModelsClient,
    device: AndroidDeviceControl,
    private val sessions: ProjectChats,
    private val settings: BackupSettings,
    private val backup: ProjectBackup,
) : ViewModel() {
    private val local = MutableStateFlow(SettingsHomeLocalState())
    val state: StateFlow<SettingsHomeUiState> = combine(providers.state, device.state, sessions.state, local, ::settingsHomeState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            settingsHomeState(providers.state.value, device.state.value, sessions.state.value, local.value))
    private var ui: SettingsHomeLocalState
        get() = local.value
        set(value) { local.value = value }

    private val loadConnection = viewModelScope.restartableLoadOperation(
        load = settings::load,
        exceptionToFailure = { "Could not load the backup settings." },
        onResult = { result ->
            ui = when (result) {
                is Result.Success -> ui.copy(connection = result.value, loading = false)
                is Result.Failure -> ui.copy(error = "Could not load the backup settings.", loading = false)
            }
        },
    )

    fun resume() {
        ui = ui.copy(loading = ui.connection == null, error = null)
        loadConnection()
    }

    fun runBackup() {
        if (ui.backingUp) return
        if (sessions.state.value.chat.phase == ChatPhase.Starting || sessions.state.value.chat.phase == ChatPhase.Responding) { ui = ui.copy(error = "Actions are running. Wait until they finish before backing up."); return }
        ui = ui.copy(backingUp = true, notice = null, error = null)
        viewModelScope.launch {
            try { val saved = backup.run().getOrElse { ui = ui.copy(error = if (it == "Actions are running. Wait until they finish before backing up.") it else "Could not complete the backup. Check the saved connection and try again."); return@launch }; currentCoroutineContext().ensureActive(); ui = ui.copy(notice = "Backup saved as ${saved}.") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(error = "Could not complete the backup. Check the saved connection and try again.") }
            finally { ui = ui.copy(backingUp = false) }
        }
    }
}
