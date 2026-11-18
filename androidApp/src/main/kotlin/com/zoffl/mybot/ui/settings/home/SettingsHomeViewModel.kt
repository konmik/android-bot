package com.zoffl.mybot.ui.settings.home

import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.Result

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettings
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
import kotlinx.coroutines.Job

data class SettingsHomeUiState(
    val providers: ProviderState = Readiness.Loading, val device: DeviceState = Readiness.Loading,
    val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

private data class SettingsHomeLocalState(
    val connection: BackupConnection? = null, val backingUp: Boolean = false,
    val notice: String? = null, val error: String? = null, val loading: Boolean = true,
)

private fun settingsHomeState(provider: ProviderState, device: DeviceState,
    local: SettingsHomeLocalState) = SettingsHomeUiState(provider, device,
    local.connection, local.backingUp, local.notice, local.error, local.loading)

class SettingsHomeViewModel(
    providers: ProviderModelsClient,
    device: AndroidDeviceControl,
    private val settings: BackupSettings,
    private val backup: ProjectBackup,
) : ViewModel() {
    private val local = MutableStateFlow(SettingsHomeLocalState())
    val state: StateFlow<SettingsHomeUiState> = combine(providers.state, device.state, local, ::settingsHomeState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            settingsHomeState(providers.state.value, device.state.value, local.value))
    private var ui: SettingsHomeLocalState
        get() = local.value
        set(value) { local.value = value }

    private var loading: Job? = null

    fun resume() {
        ui = ui.copy(loading = ui.connection == null, error = null)
        loading?.cancel()
        loading = viewModelScope.launch {
            try {
                val result = settings.load()
                currentCoroutineContext().ensureActive()
                ui = when (result) {
                    is Result.Success -> ui.copy(connection = result.value, loading = false)
                    is Result.Failure -> ui.copy(error = "Could not load the backup settings.", loading = false)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                ui = ui.copy(error = "Could not load the backup settings.", loading = false)
            }
        }
    }

    fun runBackup() {
        if (ui.backingUp) return
        ui = ui.copy(backingUp = true, notice = null, error = null)
        viewModelScope.launch {
            try { val saved = backup.run().getOrElse { ui = ui.copy(error = "Could not complete the backup. Check the saved connection and try again."); return@launch }; currentCoroutineContext().ensureActive(); ui = ui.copy(notice = "Backup saved as ${saved}.") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(error = "Could not complete the backup. Check the saved connection and try again.") }
            finally { ui = ui.copy(backingUp = false) }
        }
    }
}
