package com.zoffl.android.bot.ui.settings.backupconnection

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingButtonContent
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private enum class BackupConnectionField { Host, Port, Username, Password, Folder }

@StringRes
private fun backupFieldLabelRes(field: BackupConnectionField): Int = when (field) {
    BackupConnectionField.Host -> R.string.backup_field_host
    BackupConnectionField.Port -> R.string.backup_field_port
    BackupConnectionField.Username -> R.string.backup_field_username
    BackupConnectionField.Password -> R.string.backup_field_password
    BackupConnectionField.Folder -> R.string.backup_field_folder
}

private fun backupFieldKeyboardType(field: BackupConnectionField): KeyboardType = when (field) {
    BackupConnectionField.Host -> KeyboardType.Uri
    BackupConnectionField.Port -> KeyboardType.Number
    BackupConnectionField.Username -> KeyboardType.Text
    BackupConnectionField.Password -> KeyboardType.Password
    BackupConnectionField.Folder -> KeyboardType.Text
}

private fun readBackupField(field: BackupConnectionField, connection: BackupConnection): String = when (field) {
    BackupConnectionField.Host -> connection.host
    BackupConnectionField.Port -> connection.port
    BackupConnectionField.Username -> connection.username
    BackupConnectionField.Password -> connection.password
    BackupConnectionField.Folder -> connection.folder
}

@Composable
private fun formatBackupFieldValue(field: BackupConnectionField, value: String): String = when {
    value.isEmpty() -> stringResource(R.string.common_not_configured)
    field == BackupConnectionField.Password -> "********"
    else -> value
}

private fun buildBackupDraft(
    connection: BackupConnection,
    host: String?,
    port: String?,
    username: String?,
    password: String?,
    folder: String?,
): BackupConnection = BackupConnection(
    host = host ?: connection.host,
    port = port ?: connection.port,
    username = username ?: connection.username,
    password = password ?: connection.password,
    folder = folder ?: connection.folder,
)

@Composable
fun BackupConnectionScreen(
    onBack: () -> Unit,
    model: BackupConnectionViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val scope = rememberCoroutineScope()
    var editedHost by rememberSaveable { mutableStateOf<String?>(null) }
    var editedPort by rememberSaveable { mutableStateOf<String?>(null) }
    var editedUsername by rememberSaveable { mutableStateOf<String?>(null) }
    var editedPassword by rememberSaveable { mutableStateOf<String?>(null) }
    var editedFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var editingField by remember { mutableStateOf<BackupConnectionField?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveErrorRes by remember { mutableStateOf<Int?>(null) }

    val loading = state is BackupConnectionUiState.Loading

    SettingsPage(SettingsDestination.BackupConnection(), backEnabled = !saving, loading = loading) {
        BackHandler(enabled = saving) { }
        when (val current = state) {
            BackupConnectionUiState.Loading -> Unit
            is BackupConnectionUiState.Failed -> {
                Text(stringResource(current.errorRes), color = MaterialTheme.colorScheme.error)
            }
            is BackupConnectionUiState.Loaded -> {
                val draft = buildBackupDraft(current.connection, editedHost, editedPort, editedUsername, editedPassword, editedFolder)
                val enabled = !saving
                BackupConnectionFields(
                    draft = draft,
                    enabled = enabled,
                    saving = saving,
                    errorRes = saveErrorRes ?: current.loadErrorRes,
                    onEditField = { field -> editingField = field },
                    onBack = onBack,
                    onSave = {
                        if (saving) return@BackupConnectionFields
                        saving = true
                        saveErrorRes = null
                        scope.launch {
                            try {
                                when (val result = model.save(draft)) {
                                    is Result.Success -> onBack()
                                    is Result.Failure -> saveErrorRes = result.error
                                }
                            } finally {
                                saving = false
                            }
                        }
                    },
                )
                editingField?.let { field ->
                    BackupFieldEditor(
                        field = field,
                        initialValue = readBackupField(field, draft),
                        enabled = enabled,
                        onConfirm = { value ->
                            when (field) {
                                BackupConnectionField.Host -> editedHost = value
                                BackupConnectionField.Port -> editedPort = value
                                BackupConnectionField.Username -> editedUsername = value
                                BackupConnectionField.Password -> editedPassword = value
                                BackupConnectionField.Folder -> editedFolder = value
                            }
                            saveErrorRes = null
                            editingField = null
                        },
                        onDismiss = { editingField = null },
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupConnectionFields(
    draft: BackupConnection,
    enabled: Boolean,
    saving: Boolean,
    @StringRes errorRes: Int?,
    onEditField: (BackupConnectionField) -> Unit,
    onBack: () -> Unit,
    onSave: () -> Unit,
) {
    SettingsCategory(stringResource(R.string.backup_category_server)) {
        BackupFieldRow(BackupConnectionField.Host, draft, enabled, onEditField)
        BackupFieldRow(BackupConnectionField.Port, draft, enabled, onEditField)
    }
    SettingsCategory(stringResource(R.string.backup_category_credentials)) {
        BackupFieldRow(BackupConnectionField.Username, draft, enabled, onEditField)
        BackupFieldRow(BackupConnectionField.Password, draft, enabled, onEditField)
    }
    SettingsCategory(stringResource(R.string.backup_category_destination)) {
        BackupFieldRow(BackupConnectionField.Folder, draft, enabled, onEditField)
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
    field: BackupConnectionField,
    draft: BackupConnection,
    enabled: Boolean,
    onEditField: (BackupConnectionField) -> Unit,
) {
    val value = readBackupField(field, draft)
    SettingsRow(
        stringResource(backupFieldLabelRes(field)),
        formatBackupFieldValue(field, value),
        enabled = enabled,
    ) {
        if (enabled) onEditField(field)
    }
}

@Composable
private fun BackupFieldEditor(
    field: BackupConnectionField,
    initialValue: String,
    enabled: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val textState = remember(field, initialValue) { TextFieldState(initialValue) }
    val focusRequester = remember(field) { FocusRequester() }
    var focusRequested by remember(field) { mutableStateOf(false) }
    val fieldLabel = stringResource(backupFieldLabelRes(field))
    val fieldModifier = Modifier.fillMaxWidth().focusRequester(focusRequester).onPlaced {
        if (!focusRequested) {
            focusRequested = true
            focusRequester.requestFocus()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(fieldLabel) },
        text = { BackupDialogTextField(field, textState, fieldLabel, enabled, fieldModifier) },
        confirmButton = {
            AppOutlinedButton(onClick = { onConfirm(textState.text.toString()) }, enabled = enabled) { Text(stringResource(R.string.common_ok)) }
        },
        dismissButton = { AppOutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun BackupDialogTextField(
    field: BackupConnectionField,
    textState: TextFieldState,
    fieldLabel: String,
    enabled: Boolean,
    modifier: Modifier,
) {
    if (field == BackupConnectionField.Password) {
        OutlinedSecureTextField(
            state = textState,
            label = { Text(fieldLabel) },
            shape = MaterialTheme.shapes.extraSmall,
            keyboardOptions = KeyboardOptions(keyboardType = backupFieldKeyboardType(field)),
            textObfuscationMode = TextObfuscationMode.Hidden,
            enabled = enabled,
            modifier = modifier,
        )
    } else {
        OutlinedTextField(
            state = textState,
            label = { Text(fieldLabel) },
            shape = MaterialTheme.shapes.extraSmall,
            keyboardOptions = KeyboardOptions(keyboardType = backupFieldKeyboardType(field)),
            lineLimits = TextFieldLineLimits.SingleLine,
            enabled = enabled,
            modifier = modifier,
        )
    }
}
