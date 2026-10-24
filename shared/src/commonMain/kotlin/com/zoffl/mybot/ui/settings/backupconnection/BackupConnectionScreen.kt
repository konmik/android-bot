package com.zoffl.mybot.ui.settings.backupconnection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.BackupConnection

@Composable
internal fun BackupConnectionScreen(draft: BackupConnection, error: String?, enabled: Boolean,
    onChange: (BackupConnection) -> Unit, onSave: () -> Unit, onCancel: () -> Unit) {
    BackupField("Backup host", draft.host, enabled) { onChange(draft.copy(host = it)) }
    BackupField("Backup port", draft.port, enabled, KeyboardType.Number) { onChange(draft.copy(port = it)) }
    BackupField("Backup username", draft.username, enabled) { onChange(draft.copy(username = it)) }
    BackupField("Backup password", draft.password, enabled, KeyboardType.Password) { onChange(draft.copy(password = it)) }
    BackupField("Backup folder", draft.folder, enabled) { onChange(draft.copy(folder = it)) }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onSave, enabled = enabled) { Text("Save backup") }
        TextButton(onClick = onCancel, enabled = enabled) { Text("Cancel") }
    }
}

@Composable
private fun BackupField(label: String, value: String, enabled: Boolean,
    keyboardType: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        visualTransformation = if (keyboardType == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth())
}
