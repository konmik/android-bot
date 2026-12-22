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
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private enum class BackupField(val label: String, val keyboardType: KeyboardType) {
    Host("Backup host", KeyboardType.Uri),
    Port("Backup port", KeyboardType.Number),
    Username("Backup username", KeyboardType.Text),
    Password("Backup password", KeyboardType.Password),
    Folder("Backup folder", KeyboardType.Text),
}

private fun readBackupField(field: BackupField, connection: BackupConnection): String = when (field) {
    BackupField.Host -> connection.host
    BackupField.Port -> connection.port
    BackupField.Username -> connection.username
    BackupField.Password -> connection.password
    BackupField.Folder -> connection.folder
}

private fun updateBackupField(field: BackupField, draft: BackupConnection, value: String): BackupConnection = when (field) {
    BackupField.Host -> draft.copy(host = value)
    BackupField.Port -> draft.copy(port = value)
    BackupField.Username -> draft.copy(username = value)
    BackupField.Password -> draft.copy(password = value)
    BackupField.Folder -> draft.copy(folder = value)
}

private data class BackupFieldEdit(val field: BackupField, val value: String)

private data class BackupConnectionFormState(
    val draft: BackupConnection?,
    val busy: Boolean,
    val error: String?,
)

private fun loadedConnectionOf(state: BackupConnectionUiState): BackupConnection? =
    if (state is BackupConnectionUiState.Loaded) state.connection else null

private fun resolveStateError(state: BackupConnectionUiState): String? = when (state) {
    is BackupConnectionUiState.Loaded -> state.error
    is BackupConnectionUiState.Failed -> state.error
    BackupConnectionUiState.Loading -> null
}

private fun resolveFormState(
    state: BackupConnectionUiState,
    draft: BackupConnection?,
    saving: Boolean,
    saveError: String?,
): BackupConnectionFormState {
    val busy = state is BackupConnectionUiState.Loading || saving
    return BackupConnectionFormState(
        draft = draft ?: loadedConnectionOf(state),
        busy = busy,
        error = saveError ?: resolveStateError(state),
    )
}

private fun formatBackupFieldValue(field: BackupField, value: String): String = when {
    value.isEmpty() -> "Not configured"
    field == BackupField.Password -> "********"
    else -> value
}

@Composable
fun BackupConnectionScreen(
    onBack: () -> Unit,
    model: BackupConnectionViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var draft by remember { mutableStateOf<BackupConnection?>(null) }
    var editing by remember { mutableStateOf<BackupFieldEdit?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val form = resolveFormState(state, draft, saving, saveError)
    val enabled = !form.busy

    SettingsPage(SettingsDestination.BackupConnection(), backEnabled = !saving, loading = state is BackupConnectionUiState.Loading) {
        BackHandler(enabled = saving) { }
        val currentDraft = form.draft
        if (currentDraft == null) {
            form.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            return@SettingsPage
        }
        BackupConnectionFields(
            draft = currentDraft,
            enabled = enabled,
            saving = saving,
            error = form.error,
            onEditField = { field, value -> editing = BackupFieldEdit(field, value) },
            onBack = onBack,
            onSave = {
                if (!enabled) return@BackupConnectionFields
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
        )
        editing?.let { edit ->
            BackupFieldEditor(
                edit = edit,
                enabled = enabled,
                onValueChange = { editing = edit.copy(value = it) },
                onConfirm = {
                    draft = updateBackupField(edit.field, currentDraft, edit.value)
                    editing = null
                    saveError = null
                },
                onDismiss = { editing = null },
            )
        }
    }
}

@Composable
private fun BackupConnectionFields(
    draft: BackupConnection,
    enabled: Boolean,
    saving: Boolean,
    error: String?,
    onEditField: (BackupField, String) -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    SettingsCategory("Server") {
        BackupFieldRow(BackupField.Host, draft, enabled, onEditField)
        BackupFieldRow(BackupField.Port, draft, enabled, onEditField)
    }
    SettingsCategory("Credentials") {
        BackupFieldRow(BackupField.Username, draft, enabled, onEditField)
        BackupFieldRow(BackupField.Password, draft, enabled, onEditField)
    }
    SettingsCategory("Destination") {
        BackupFieldRow(BackupField.Folder, draft, enabled, onEditField)
    }
    error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppOutlinedButton(onClick = onBack, enabled = enabled) { Text("Cancel") }
        Button(onClick = onSave, enabled = enabled) {
            LoadingButtonContent(saving) { Text("Save backup") }
        }
    }
}

@Composable
private fun BackupFieldRow(
    field: BackupField,
    draft: BackupConnection,
    enabled: Boolean,
    onEditField: (BackupField, String) -> Unit,
) {
    val value = readBackupField(field, draft)
    SettingsRow(
        field.label,
        formatBackupFieldValue(field, value),
        enabled = enabled,
    ) {
        if (enabled) onEditField(field, value)
    }
}

@Composable
private fun BackupFieldEditor(
    edit: BackupFieldEdit,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val focusRequester = remember(edit.field) { FocusRequester() }
    var focusRequested by remember(edit.field) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(edit.field.label) },
        text = {
            OutlinedTextField(
                value = edit.value,
                onValueChange = onValueChange,
                label = { Text(edit.field.label) },
                shape = MaterialTheme.shapes.extraSmall,
                keyboardOptions = KeyboardOptions(keyboardType = edit.field.keyboardType),
                visualTransformation = if (edit.field == BackupField.Password) PasswordVisualTransformation() else VisualTransformation.None,
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).onPlaced {
                    if (!focusRequested) {
                        focusRequested = true
                        focusRequester.requestFocus()
                    }
                },
            )
        },
        confirmButton = {
            AppOutlinedButton(onClick = onConfirm, enabled = enabled) { Text("OK") }
        },
        dismissButton = { AppOutlinedButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
