package com.zoffl.mybot.ui.settings.home

import com.zoffl.mybot.result.getOrElse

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
import kotlinx.coroutines.Job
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

    private var loadJob: Job? = null
    private var generation = 0L

    init { viewModelScope.launch { service.state.collect { ui = ui.copy(app = it) } } }

    fun resume() {
        val expected = ++generation
        loadJob?.cancel()
        ui = ui.copy(loading = true, error = null)
        loadJob = viewModelScope.launch {
            try {
                val loaded = settings.load().getOrElse { if (generation == expected) ui = ui.copy(error = "Could not load the backup settings."); return@launch }
                currentCoroutineContext().ensureActive()
                if (generation == expected) ui = ui.copy(connection = loaded)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (generation == expected) ui = ui.copy(error = "Could not load the backup settings.") }
            finally { if (generation == expected) ui = ui.copy(loading = false) }
        }
    }

    fun pause() { generation++; loadJob?.cancel(); loadJob = null; ui = ui.copy(loading = false) }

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
