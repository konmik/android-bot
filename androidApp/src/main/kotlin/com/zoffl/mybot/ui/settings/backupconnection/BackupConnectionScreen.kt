package com.zoffl.mybot.ui.settings.backupconnection

import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private data class BackupFieldEdit(val field: BackupField, val value: String)

@Composable
fun BackupConnectionScreen(
    onBack: () -> Unit,
    model: BackupConnectionViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var draft by remember { mutableStateOf<BackupConnection?>(null) }
    var initialized by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<BackupFieldEdit?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(state.loading, state.connection) {
        if (!state.loading && !initialized) {
            draft = state.connection
            initialized = true
        }
    }

    val currentDraft = draft ?: state.connection.takeIf { !initialized }
    val error = saveError ?: state.error
    val enabled = !state.loading && !saving

    SettingsPage(SettingsDestination.BackupConnection(), backEnabled = !saving, loading = saving || state.loading) {
        BackHandler(enabled = saving) { }
        if (currentDraft == null) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            return@SettingsPage
        }
        val fieldRow: @Composable (BackupField) -> Unit = { field ->
            val value = field.read(currentDraft)
            SettingsRow(
                field.label,
                if (value.isEmpty()) "Not configured" else if (field == BackupField.Password) "********" else value,
                enabled = enabled,
            ) {
                if (enabled) editing = BackupFieldEdit(field, value)
            }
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
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = onBack, enabled = enabled) { Text("Cancel") }
            Button(
                onClick = {
                    if (!enabled) return@Button
                    saving = true
                    saveError = null
                    scope.launch {
                        try {
                            when (val result = model.save(currentDraft)) {
                                is Result.Success -> {
                                    draft = result.value
                                    onBack()
                                }
                                is Result.Failure -> saveError = result.error
                            }
                        } finally {
                            saving = false
                        }
                    }
                },
                enabled = enabled,
            ) { Text("Save backup") }
        }
        editing?.let { edit ->
            val focusRequester = remember(edit.field) { FocusRequester() }
            AlertDialog(
                onDismissRequest = { editing = null },
                title = { Text(edit.field.label) },
                text = {
                    OutlinedTextField(
                        value = edit.value,
                        onValueChange = { editing = edit.copy(value = it) },
                        label = { Text(edit.field.label) },
                        shape = MaterialTheme.shapes.extraSmall,
                        keyboardOptions = KeyboardOptions(keyboardType = edit.field.keyboardType),
                        visualTransformation = if (edit.field == BackupField.Password) PasswordVisualTransformation() else VisualTransformation.None,
                        singleLine = true,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    )
                    LaunchedEffect(edit.field) { focusRequester.requestFocus() }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            draft = edit.field.update(currentDraft, edit.value)
                            editing = null
                            saveError = null
                        },
                        enabled = enabled,
                    ) { Text("OK") }
                },
                dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
            )
        }
    }
}
