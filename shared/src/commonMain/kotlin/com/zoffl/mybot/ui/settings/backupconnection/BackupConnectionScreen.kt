package com.zoffl.mybot.ui.settings.backupconnection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.settings.BackupConnection

private fun interface BackupFieldUpdate {
    operator fun invoke(draft: BackupConnection, value: String): BackupConnection
}

private enum class BackupField(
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

private data class BackupFieldEdit(val field: BackupField, val value: String)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BackupConnectionScreen(draft: BackupConnection, error: String?, enabled: Boolean,
    onChange: (BackupConnection) -> Unit, onSave: () -> Unit, onCancel: () -> Unit) {
    var editing by remember { mutableStateOf<BackupFieldEdit?>(null) }
    val fieldRow: @Composable (BackupField) -> Unit = { field ->
        val value = field.read(draft)
        SettingsRow(field.label,
            if (value.isEmpty()) "Not configured" else if (field == BackupField.Password) "********" else value,
            enabled = enabled) { editing = BackupFieldEdit(field, value) }
    }
    SettingsCategory("Server") {
        fieldRow(BackupField.Host)
        fieldRow(BackupField.Port)
    }
    SettingsCategory("Credentials") {
        fieldRow(BackupField.Username)
        fieldRow(BackupField.Password)
    }
    SettingsCategory("Destination") {
        fieldRow(BackupField.Folder)
    }
    error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onCancel, enabled = enabled) { Text("Cancel") }
        Button(onClick = onSave, enabled = enabled) { Text("Save backup") }
    }
    editing?.let { edit ->
        val focusRequester = remember(edit.field) { FocusRequester() }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(edit.field.label) },
            text = {
                OutlinedTextField(value = edit.value, onValueChange = { editing = edit.copy(value = it) },
                    label = { Text(edit.field.label) },
                    shape = MaterialTheme.shapes.extraSmall,
                    keyboardOptions = KeyboardOptions(keyboardType = edit.field.keyboardType),
                    visualTransformation = if (edit.field == BackupField.Password) PasswordVisualTransformation() else VisualTransformation.None,
                    singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth().focusRequester(focusRequester))
                LaunchedEffect(edit.field) { focusRequester.requestFocus() }
            },
            confirmButton = {
                TextButton(onClick = {
                    onChange(edit.field.update(draft, edit.value))
                    editing = null
                }, enabled = enabled) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
        )
    }
}
