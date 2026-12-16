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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.ui.components.AppOutlinedButton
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

    val loadedConnection = (state as? BackupConnectionUiState.Loaded)?.connection
    val loading = state is BackupConnectionUiState.Loading
    val stateError = when (val current = state) {
        is BackupConnectionUiState.Loaded -> current.error
        is BackupConnectionUiState.Failed -> current.error
        BackupConnectionUiState.Loading -> null
    }

    LaunchedEffect(loading, loadedConnection) {
        if (!loading && !initialized) {
            draft = loadedConnection
            initialized = true
        }
    }

    val currentDraft = draft ?: loadedConnection.takeIf { !initialized }
    val error = saveError ?: stateError
    val enabled = !loading && !saving

    SettingsPage(SettingsDestination.BackupConnection(), backEnabled = !saving, loading = saving || loading) {
        BackHandler(enabled = saving) { }
        if (currentDraft == null) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            return@SettingsPage
        }
        val fieldRow: @Composable (BackupField) -> Unit = { field ->
            val value = readBackupField(field, currentDraft)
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
            AppOutlinedButton(onClick = onBack, enabled = enabled) { Text("Cancel") }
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
                    AppOutlinedButton(
                        onClick = {
                            draft = updateBackupField(edit.field, currentDraft, edit.value)
                            editing = null
                            saveError = null
                        },
                        enabled = enabled,
                    ) { Text("OK") }
                },
                dismissButton = { AppOutlinedButton(onClick = { editing = null }) { Text("Cancel") } },
            )
        }
    }
}
