package com.zoffl.mybot.ui.settings.backupconnection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.SettingsPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class BackupSettingsActions(
    val loadBackup: suspend () -> BackupConnection,
    val saveBackup: suspend (BackupConnection) -> Unit,
    val onBackup: suspend () -> String,
)

internal class BackupSettingsViewModel(private val service: AppStateService) : ViewModel() {
    val appState = service.state
    private var ui
        get() = service.state.value.settings
        set(value) { service.update { it.copy(settings = value) } }
    private data class Binding(val service: AppStateService, val scope: CoroutineScope, val actions: BackupSettingsActions) {
        fun saving(value: Boolean) = service.update { it.copy(settingsSaving = value) }
    }
    private var binding: Binding? = null
    private fun currentBinding() = checkNotNull(binding)
    private var observationJob: Job? = null
    private var previousPage: SettingsDestination = SettingsDestination.Home()

    fun bind(actions: BackupSettingsActions, scope: CoroutineScope = viewModelScope) { binding = Binding(service, scope, actions) }

    fun start() {
        if (observationJob != null) return
        observationJob = currentBinding().scope.launch {
            launch { loadBackup() }
            appState.map { it.settings.page }.distinctUntilChanged().collect { pageChanged(it) }
        }
    }

    fun pageChanged(page: SettingsDestination) {
        if (previousPage == SettingsDestination.BackupConnection() && page != previousPage) ui = ui.copy(backupError = null)
        if (page != previousPage && page == SettingsDestination.BackupConnection()) ui.savedBackup?.let { ui = ui.copy(backup = it) }
        previousPage = page
    }

    override fun onCleared() { if (binding != null) leave() }

    fun leave() {
        observationJob?.cancel()
        observationJob = null
        currentBinding().saving(false)
        binding = null
    }

    suspend fun loadBackup() {
        if (ui.savedBackup != null) return
        val current = currentBinding()
        current.saving(true)
        try {
            val saved = current.actions.loadBackup()
            ui = ui.copy(savedBackup = saved, backup = saved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ui = ui.copy(backupError = "Could not load the backup settings.")
        } finally {
            ui = ui.copy(phase = SettingsPhase.Editing)
            current.saving(false)
        }
    }

    fun editBackup(connection: BackupConnection) {
        if (ui.enabled) ui = ui.copy(backup = connection, backupError = null)
    }

    fun retryBackup() {
        if (!ui.enabled) return
        ui = ui.copy(phase = SettingsPhase.Loading, backupError = null)
        currentBinding().scope.launch { loadBackup() }
    }

    fun saveConnection() {
        if (!ui.enabled || ui.savedBackup == null) return
        val current = currentBinding()
        val connection = ui.backup.normalized()
        val error = connection.validationError()
        ui = ui.copy(backupError = error)
        if (error != null) return
        ui = ui.copy(phase = SettingsPhase.SavingBackup)
        current.saving(true)
        current.scope.launch {
            try {
                current.actions.saveBackup(connection)
                ui = ui.copy(savedBackup = connection, backupError = null, notice = "Backup settings saved.")
                ui = ui.copy(page = SettingsDestination.Home())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ui = ui.copy(backupError = "Could not save the backup settings. Try again.")
            } finally {
                ui = ui.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

    fun runBackup() {
        if (!ui.enabled) return
        val current = currentBinding()
        ui = ui.copy(notice = null)
        if (current.service.state.value.actionsRunning) {
            ui = ui.copy(backupError = BackupBusyException().message)
            return
        }
        ui = ui.copy(phase = SettingsPhase.BackingUp, backupError = null)
        current.saving(true)
        current.scope.launch {
            try { ui = ui.copy(notice = "Backup saved as ${current.actions.onBackup()}.") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (busy: BackupBusyException) { ui = ui.copy(backupError = busy.message) }
            catch (_: Exception) { ui = ui.copy(backupError = "Could not complete the backup. Check the saved connection and try again.") }
            finally {
                ui = ui.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

}
