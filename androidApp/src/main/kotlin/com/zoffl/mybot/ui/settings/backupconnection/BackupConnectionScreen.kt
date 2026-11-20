package com.zoffl.mybot.ui.settings.backupconnection

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.components.ContentReloadProgress
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment

@Composable
fun BackupConnectionScreen(onBack: () -> Unit,
    model: BackupConnectionViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    SettingsPage(SettingsDestination.BackupConnection(), backEnabled = !state.saving, loading = state.saving || state.loading && state.draft == null) {
        val draft = state.draft
        val error = state.error
        val enabled = !state.loading && !state.saving
        BackHandler(enabled = state.saving) { }
        LifecycleResumeEffect(state.saved) {
            if (state.saved) onBack()
            onPauseOrDispose { }
        }
        if (draft == null) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!state.loading) TextButton(onClick = model::load) { Text("Retry") }
            return@SettingsPage
        }
        val editing = state.editing
        val fieldRow: @Composable (BackupField) -> Unit = { field ->
            val value = field.read(draft)
            SettingsRow(field.label,
                if (value.isEmpty()) "Not configured" else if (field == BackupField.Password) "********" else value,
                enabled = enabled) { model.edit(field) }
        }
        Box(Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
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
            }
            ContentReloadProgress(state.loading)
        }
        error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
        FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onBack, enabled = enabled) { Text("Cancel") }
            Button(onClick = model::save, enabled = enabled) { Text("Save backup") }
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
                    TextButton(onClick = model::confirm, enabled = enabled) { Text("OK") }
                },
                dismissButton = { TextButton(onClick = model::cancel) { Text("Cancel") } },
            )
        }
    }
}
