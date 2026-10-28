package com.zoffl.mybot.ui.settings.backupconnection

import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.settings.BackupConnection

internal fun interface BackupFieldUpdate {
    operator fun invoke(draft: BackupConnection, value: String): BackupConnection
}

internal enum class BackupField(
    val label: String,
    val keyboardType: KeyboardType,
    val read: (BackupConnection) -> String,
    val update: BackupFieldUpdate,
) {
    Host("Backup host", KeyboardType.Uri, { it.host }, { draft, value -> draft.copy(host = value) }),
    Port("Backup port", KeyboardType.Number, { it.port }, { draft, value -> draft.copy(port = value) }),
    Username("Backup username", KeyboardType.Text, { it.username }, { draft, value -> draft.copy(username = value) }),
    Password("Backup password", KeyboardType.Password, { it.password }, { draft, value -> draft.copy(password = value) }),
    Folder("Backup folder", KeyboardType.Text, { it.folder }, { draft, value -> draft.copy(folder = value) }),
}

internal data class BackupFieldEdit(val field: BackupField, val value: String)

internal data class BackupConnectionUiState(
    val editing: BackupFieldEdit? = null,
    val draft: BackupConnection? = null,
    val loading: Boolean = true,
    val saving: Boolean = false,
    val saved: Boolean = false,
    val error: String? = null,
)

internal class BackupConnectionViewModel(private val store: com.zoffl.mybot.settings.BackupConnectionStore) : ViewModel() {
    private val mutableState = MutableStateFlow(BackupConnectionUiState())
    val state = mutableState.asStateFlow()
    private var ui: BackupConnectionUiState
        get() = state.value
        set(value) { mutableState.value = value }

    init { load() }

    fun load() {
        ui = ui.copy(loading = true, error = null)
        viewModelScope.launch {
            try { val loaded = store.load(); currentCoroutineContext().ensureActive(); ui = ui.copy(draft = loaded) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(error = "Could not load the backup settings.") }
            finally { ui = ui.copy(loading = false) }
        }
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
            try { store.save(connection); currentCoroutineContext().ensureActive(); ui = ui.copy(draft = connection, saved = true) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { ui = ui.copy(error = "Could not save the backup settings. Try again.") }
            finally { ui = ui.copy(saving = false) }
        }
    }
}
