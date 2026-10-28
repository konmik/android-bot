package com.zoffl.mybot.ui.settings.backupconnection

import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.AppStateService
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

internal data class BackupConnectionUiState(val editing: BackupFieldEdit? = null)

internal class BackupConnectionViewModel(service: AppStateService) : ViewModel() {
    val appState = service.state
    private val mutableState = MutableStateFlow(BackupConnectionUiState())
    val state = mutableState.asStateFlow()
    private var editing: BackupFieldEdit?
        get() = state.value.editing
        set(value) { mutableState.value = BackupConnectionUiState(value) }

    fun edit(field: BackupField, draft: BackupConnection) { editing = BackupFieldEdit(field, field.read(draft)) }
    fun change(value: String) { editing = editing?.copy(value = value) }
    fun cancel() { editing = null }
    fun confirm(draft: BackupConnection, onChange: (BackupConnection) -> Unit) {
        val edit = editing ?: return
        onChange(edit.field.update(draft, edit.value))
        editing = null
    }
}
