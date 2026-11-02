package com.zoffl.mybot.ui.settings.backupconnection

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.utils.restartableLoadOperation
import com.zoffl.mybot.result.handleFailure

import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupConnectionStore
import kotlinx.coroutines.CancellationException

enum class BackupField(val label: String, val keyboardType: KeyboardType) {
    Host("Backup host", KeyboardType.Uri),
    Port("Backup port", KeyboardType.Number),
    Username("Backup username", KeyboardType.Text),
    Password("Backup password", KeyboardType.Password),
    Folder("Backup folder", KeyboardType.Text);

    fun read(connection: BackupConnection): String = when (this) {
        Host -> connection.host
        Port -> connection.port
        Username -> connection.username
        Password -> connection.password
        Folder -> connection.folder
    }

    fun update(draft: BackupConnection, value: String): BackupConnection = when (this) {
        Host -> draft.copy(host = value)
        Port -> draft.copy(port = value)
        Username -> draft.copy(username = value)
        Password -> draft.copy(password = value)
        Folder -> draft.copy(folder = value)
    }
}

data class BackupFieldEdit(val field: BackupField, val value: String)

data class BackupConnectionUiState(
    val editing: BackupFieldEdit? = null,
    val draft: BackupConnection? = null,
    val loading: Boolean = true,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val error: String? = null,
)

class BackupConnectionViewModel(private val store: BackupConnectionStore) : ViewModel() {
    private val mutableState = MutableStateFlow(BackupConnectionUiState())
    val state = mutableState.asStateFlow()
    private var ui: BackupConnectionUiState
        get() = state.value
        set(value) { mutableState.value = value }

    private val loadConnection = viewModelScope.restartableLoadOperation(
        load = store::load,
        exceptionToFailure = { "Could not load the backup settings." },
        onResult = { result ->
            ui = when (result) {
                is Result.Success -> ui.copy(draft = result.value, loading = false)
                is Result.Failure -> ui.copy(error = "Could not load the backup settings.", loading = false)
            }
        },
    )

    init { load() }

    fun load() {
        if (ui.saving) return
        ui = ui.copy(loading = true, error = null)
        loadConnection()
    }

    fun edit(field: BackupField) {
        val draft = ui.draft ?: return
        if (!ui.loading && !ui.saving) ui = ui.copy(editing = BackupFieldEdit(field, field.read(draft)))
    }
    fun change(value: String) { ui = ui.copy(editing = ui.editing?.copy(value = value)) }
    fun cancel() { ui = ui.copy(editing = null) }
    fun confirm() {
        val edit = ui.editing ?: return
        val draft = ui.draft ?: return
        ui = ui.copy(draft = edit.field.update(draft, edit.value), editing = null, error = null)
    }

    fun save() {
        if (ui.loading || ui.saving || ui.saved) return
        val connection = (ui.draft ?: return).normalized()
        val error = connection.validationError()
        ui = ui.copy(error = error)
        if (error != null) return
        ui = ui.copy(saving = true)
        viewModelScope.launch {
            try { store.save(connection).handleFailure { ui = ui.copy(error = "Could not save the backup settings. Try again."); return@launch }; currentCoroutineContext().ensureActive(); ui = ui.copy(draft = connection, saved = true) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(error = "Could not save the backup settings. Try again.") }
            finally { ui = ui.copy(saving = false) }
        }
    }
}
