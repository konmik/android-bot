package com.zoffl.mybot.ui.settings.home

import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.utils.restartableLoadOperation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.backup.BackupTransfer
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.BackupConnectionStore
import com.zoffl.mybot.settings.ProviderSession
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.projects.ProjectSessionsState
import com.zoffl.mybot.chat.ChatPhase
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class SettingsHomeUiState(
    val catalog: ProviderCatalog? = null, val deviceConnected: Boolean = false, val actionsRunning: Boolean = false,
    val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

class SettingsHomeViewModel(
    providers: ProviderSession,
    device: StateFlow<DeviceControlState>,
    private val sessions: StateFlow<ProjectSessionsState>,
    private val settings: BackupConnectionStore,
    private val backup: BackupTransfer,
) : ViewModel() {
    private val mutableState = MutableStateFlow(SettingsHomeUiState(catalog = providers.state.value.catalog, deviceConnected = device.value.connected,
        actionsRunning = sessions.value.chat.phase == ChatPhase.Starting || sessions.value.chat.phase == ChatPhase.Responding))
    val state = mutableState.asStateFlow()
    private var ui: SettingsHomeUiState
        get() = state.value
        set(value) { mutableState.value = value }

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

    init {
        viewModelScope.launch {
            combine(providers.state, device, sessions) { provider, control, session ->
                Triple(provider.catalog, control.connected,
                    session.chat.phase == ChatPhase.Starting || session.chat.phase == ChatPhase.Responding)
            }.collect { (catalog, connected, running) ->
                ui = ui.copy(catalog = catalog, deviceConnected = connected, actionsRunning = running)
            }
        }
    }

    fun resume() {
        ui = ui.copy(loading = true, error = null)
        loadConnection()
    }

    fun runBackup() {
        if (ui.backingUp) return
        if (sessions.value.chat.phase == ChatPhase.Starting || sessions.value.chat.phase == ChatPhase.Responding) { ui = ui.copy(error = "Actions are running. Wait until they finish before backing up."); return }
        ui = ui.copy(backingUp = true, notice = null, error = null)
        viewModelScope.launch {
            try { val saved = backup.run().getOrElse { ui = ui.copy(error = if (it == "Actions are running. Wait until they finish before backing up.") it else "Could not complete the backup. Check the saved connection and try again."); return@launch }; currentCoroutineContext().ensureActive(); ui = ui.copy(notice = "Backup saved as ${saved}.") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(error = "Could not complete the backup. Check the saved connection and try again.") }
            finally { ui = ui.copy(backingUp = false) }
        }
    }
}
