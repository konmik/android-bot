package com.zoffl.mybot.ui.settings.backupconnection

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.ViewModel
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

internal class BackupConnectionViewModel : ViewModel() {
    var editing by mutableStateOf<BackupFieldEdit?>(null)
        private set

    fun edit(field: BackupField, draft: BackupConnection) { editing = BackupFieldEdit(field, field.read(draft)) }
    fun change(value: String) { editing = editing?.copy(value = value) }
    fun cancel() { editing = null }
    fun confirm(draft: BackupConnection, onChange: (BackupConnection) -> Unit) {
        val edit = editing ?: return
        onChange(edit.field.update(draft, edit.value))
        editing = null
    }
}
