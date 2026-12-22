package com.zoffl.mybot.ui.settings.backupconnection

import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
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

private enum class BackupField(@StringRes val labelRes: Int, val keyboardType: KeyboardType) {
    Host(R.string.backup_field_host, KeyboardType.Uri),
    Port(R.string.backup_field_port, KeyboardType.Number),
    Username(R.string.backup_field_username, KeyboardType.Text),
    Password(R.string.backup_field_password, KeyboardType.Password),
    Folder(R.string.backup_field_folder, KeyboardType.Text),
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
    @StringRes val errorRes: Int?,
)

private fun loadedConnectionOf(state: BackupConnectionUiState): BackupConnection? =
    if (state is BackupConnectionUiState.Loaded) state.connection else null

@StringRes
private fun resolveStateError(state: BackupConnectionUiState): Int? = when (state) {
    is BackupConnectionUiState.Loaded -> state.errorRes
    is BackupConnectionUiState.Failed -> state.errorRes
    BackupConnectionUiState.Loading -> null
}

private fun resolveFormState(
    state: BackupConnectionUiState,
    draft: BackupConnection?,
    saving: Boolean,
    @StringRes saveErrorRes: Int?,
): BackupConnectionFormState {
    val busy = state is BackupConnectionUiState.Loading || saving
    return BackupConnectionFormState(
        draft = draft ?: loadedConnectionOf(state),
        busy = busy,
        errorRes = saveErrorRes ?: resolveStateError(state),
    )
}

@Composable
private fun formatBackupFieldValue(field: BackupField, value: String): String = when {
    value.isEmpty() -> stringResource(R.string.common_not_configured)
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
    var saveErrorRes by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val form = resolveFormState(state, draft, saving, saveErrorRes)
    val enabled = !form.busy

    SettingsPage(SettingsDestination.BackupConnection(), backEnabled = !saving, loading = state is BackupConnectionUiState.Loading) {
        BackHandler(enabled = saving) { }
        val currentDraft = form.draft
        if (currentDraft == null) {
            form.errorRes?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            return@SettingsPage
        }
        BackupConnectionFields(
            draft = currentDraft,
            enabled = enabled,
            saving = saving,
            errorRes = form.errorRes,
            onEditField = { field, value -> editing = BackupFieldEdit(field, value) },
            onBack = onBack,
            onSave = {
                if (!enabled) return@BackupConnectionFields
                saving = true
                saveErrorRes = null
                scope.launch {
                    try {
                        when (val result = model.save(currentDraft)) {
                            is Result.Success -> {
                                draft = result.value
                                onBack()
                            }
                            is Result.Failure -> saveErrorRes = result.error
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
                    saveErrorRes = null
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
    @StringRes errorRes: Int?,
    onEditField: (BackupField, String) -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    SettingsCategory(stringResource(R.string.backup_category_server)) {
        BackupFieldRow(BackupField.Host, draft, enabled, onEditField)
        BackupFieldRow(BackupField.Port, draft, enabled, onEditField)
    }
    SettingsCategory(stringResource(R.string.backup_category_credentials)) {
        BackupFieldRow(BackupField.Username, draft, enabled, onEditField)
        BackupFieldRow(BackupField.Password, draft, enabled, onEditField)
    }
    SettingsCategory(stringResource(R.string.backup_category_destination)) {
        BackupFieldRow(BackupField.Folder, draft, enabled, onEditField)
    }
    errorRes?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppOutlinedButton(onClick = onBack, enabled = enabled) { Text(stringResource(R.string.common_cancel)) }
        Button(onClick = onSave, enabled = enabled) {
            LoadingButtonContent(saving) { Text(stringResource(R.string.common_save)) }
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
        stringResource(field.labelRes),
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
    val fieldLabel = stringResource(edit.field.labelRes)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(fieldLabel) },
        text = {
            OutlinedTextField(
                value = edit.value,
                onValueChange = onValueChange,
                label = { Text(fieldLabel) },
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
            AppOutlinedButton(onClick = onConfirm, enabled = enabled) { Text(stringResource(R.string.common_ok)) }
        },
        dismissButton = { AppOutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}
