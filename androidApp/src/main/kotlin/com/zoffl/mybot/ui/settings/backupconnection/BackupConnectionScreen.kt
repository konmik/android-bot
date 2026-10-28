package com.zoffl.mybot.ui.settings.backupconnection

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.settings.BackupConnection

@Composable
internal fun BackupConnectionScreen(onChange: (BackupConnection) -> Unit, onSave: () -> Unit, onCancel: () -> Unit,
    service: AppStateService = koinInject(), model: BackupConnectionViewModel = viewModel { BackupConnectionViewModel(service) }) {
    val appState by model.appState.collectAsState()
    val state by model.state.collectAsState()
    val draft = appState.settings.backup
    val error = appState.settings.backupError
    val enabled = appState.settings.enabled
    val editing = state.editing
    androidx.compose.runtime.DisposableEffect(model) { onDispose { model.cancel() } }
    val fieldRow: @Composable (BackupField) -> Unit = { field ->
        val value = field.read(draft)
        SettingsRow(field.label,
            if (value.isEmpty()) "Not configured" else if (field == BackupField.Password) "********" else value,
            enabled = enabled) { model.edit(field, draft) }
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
            onDismissRequest = model::cancel,
            title = { Text(edit.field.label) },
            text = {
                OutlinedTextField(value = edit.value, onValueChange = model::change,
                    label = { Text(edit.field.label) },
                    shape = MaterialTheme.shapes.extraSmall,
                    keyboardOptions = KeyboardOptions(keyboardType = edit.field.keyboardType),
                    visualTransformation = if (edit.field == BackupField.Password) PasswordVisualTransformation() else VisualTransformation.None,
                    singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth().focusRequester(focusRequester))
                LaunchedEffect(edit.field) { focusRequester.requestFocus() }
            },
            confirmButton = {
                TextButton(onClick = {
                    model.confirm(draft, onChange)
                }, enabled = enabled) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = model::cancel) { Text("Cancel") } },
        )
    }
}
