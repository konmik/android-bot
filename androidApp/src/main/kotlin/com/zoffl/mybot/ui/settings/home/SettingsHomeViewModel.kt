package com.zoffl.mybot.ui.settings.home

import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.utils.restartableLoadOperation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.backup.BackupTransfer
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.BackupConnectionStore
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class SettingsHomeUiState(
    val app: AppState, val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

class SettingsHomeViewModel(
    service: AppStateService,
    private val settings: BackupConnectionStore,
    private val backup: BackupTransfer,
) : ViewModel() {
    private val mutableState = MutableStateFlow(SettingsHomeUiState(service.state.value))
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

    init { viewModelScope.launch { service.state.collect { ui = ui.copy(app = it) } } }

    fun resume() {
        ui = ui.copy(loading = true, error = null)
        loadConnection()
    }

    fun runBackup() {
        if (ui.backingUp) return
        if (ui.app.actionsRunning) { ui = ui.copy(error = "Actions are running. Wait until they finish before backing up."); return }
        ui = ui.copy(backingUp = true, notice = null, error = null)
        viewModelScope.launch {
            try { val saved = backup.run().getOrElse { ui = ui.copy(error = if (it == "Actions are running. Wait until they finish before backing up.") it else "Could not complete the backup. Check the saved connection and try again."); return@launch }; currentCoroutineContext().ensureActive(); ui = ui.copy(notice = "Backup saved as ${saved}.") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(error = "Could not complete the backup. Check the saved connection and try again.") }
            finally { ui = ui.copy(backingUp = false) }
        }
    }
}
