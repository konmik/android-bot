package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.zoffl.mybot.settings.validApiKey
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.backup.BackupBusyException

private enum class SettingsPhase { Loading, Editing, SavingKey, SavingBackup, BackingUp }

@Composable
internal fun SettingsScreen(
    loadKey: suspend () -> String,
    saveKey: suspend (String) -> Unit,
    onSaving: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSaved: () -> Unit,
    loadBackup: suspend () -> BackupConnection = { BackupConnection() },
    saveBackup: suspend (BackupConnection) -> Unit = {},
    onBackupSaved: () -> Unit = onSaved,
    actionsRunning: Boolean = false,
    onBackup: suspend () -> String = { error("Backup is unavailable.") },
    deviceControlConnected: Boolean = false,
    onDeviceControlSettings: () -> Unit = {},
) {
    var draft by remember { mutableStateOf("") }
    var phase by remember { mutableStateOf(SettingsPhase.Loading) }
    var error by remember { mutableStateOf<String?>(null) }
    var backup by remember { mutableStateOf(BackupConnection()) }
    var backupNotice by remember { mutableStateOf<String?>(null) }
    var backupError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        try {
            draft = loadKey()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "Could not load the API key."
        }
        try {
            backup = loadBackup()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            backupError = "Could not load the backup settings."
        }
        phase = SettingsPhase.Editing
    }
    Scaffold(modifier = Modifier.imePadding()) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            IconButton(onClick = onCancel, enabled = phase == SettingsPhase.Editing) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text("Settings", style = MaterialTheme.typography.headlineMedium)
            Text("Device control", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(if (deviceControlConnected) Color(0xFF22C55E) else Color(0xFFEF4444), CircleShape))
                Text(if (deviceControlConnected) "Android debugging connected." else "Android debugging disconnected.",
                    style = MaterialTheme.typography.titleMedium)
            }
            Text("Allow Pi to capture screenshots, tap controls, enter text, and navigate your device through Android debugging. Stop active control from the MyBot notification.")
            Button(onClick = onDeviceControlSettings) { Text("Android debugging") }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it; error = null },
                label = { Text("API key") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                enabled = phase == SettingsPhase.Editing,
                isError = error != null,
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = phase == SettingsPhase.Editing,
                    onClick = {
                        val key = draft.trim()
                        if (!validApiKey(key)) {
                            error = "Enter a valid API key."
                        } else {
                            phase = SettingsPhase.SavingKey
                            onSaving(true)
                            scope.launch {
                                try {
                                    saveKey(key)
                                    onSaved()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    error = "Could not save the API key. Try again."
                                } finally {
                                    phase = SettingsPhase.Editing
                                    onSaving(false)
                                }
                            }
                        }
                    },
                ) { Text("Save") }
                TextButton(onClick = onCancel, enabled = phase == SettingsPhase.Editing) { Text("Cancel") }
            }
            Text("Backup connection", style = MaterialTheme.typography.titleLarge)
            BackupField("Backup host", backup.host, phase == SettingsPhase.Editing) {
                backup = backup.copy(host = it); backupError = null
            }
            BackupField("Backup port", backup.port, phase == SettingsPhase.Editing, KeyboardType.Number) {
                backup = backup.copy(port = it); backupError = null
            }
            BackupField("Backup username", backup.username, phase == SettingsPhase.Editing) {
                backup = backup.copy(username = it); backupError = null
            }
            OutlinedTextField(
                value = backup.password,
                onValueChange = { backup = backup.copy(password = it); backupError = null },
                label = { Text("Backup password") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                enabled = phase == SettingsPhase.Editing,
                modifier = Modifier.fillMaxWidth(),
            )
            BackupField("Backup folder", backup.folder, phase == SettingsPhase.Editing) {
                backup = backup.copy(folder = it); backupError = null
            }
            backupError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(
                enabled = phase == SettingsPhase.Editing,
                onClick = {
                    val connection = backup.normalized()
                    backupError = connection.validationError()
                    if (backupError == null) {
                        phase = SettingsPhase.SavingBackup
                        onSaving(true)
                        scope.launch {
                            try {
                                saveBackup(connection)
                                onBackupSaved()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                backupError = "Could not save the backup settings. Try again."
                            } finally {
                                phase = SettingsPhase.Editing
                                onSaving(false)
                            }
                        }
                    }
                },
            ) { Text("Save backup") }
            Text("Back up conversations and projects using the saved connection settings.")
            Button(
                enabled = phase == SettingsPhase.Editing,
                onClick = {
                    backupNotice = null
                    if (actionsRunning) {
                        backupError = BackupBusyException().message
                    } else {
                        phase = SettingsPhase.BackingUp
                        backupError = null
                        onSaving(true)
                        scope.launch {
                            try {
                                val filename = onBackup()
                                backupNotice = "Backup saved as $filename."
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (busy: BackupBusyException) {
                                backupError = busy.message
                            } catch (_: Exception) {
                                backupError = "Could not complete the backup. Check the saved connection and try again."
                            } finally {
                                phase = SettingsPhase.Editing
                                onSaving(false)
                            }
                        }
                    }
                },
            ) { Text("Back up now") }
            when (phase) {
                SettingsPhase.SavingKey -> Text("Saving API key…")
                SettingsPhase.SavingBackup -> Text("Saving backup settings…")
                SettingsPhase.BackingUp -> Text("Backing up…")
                else -> Unit
            }
            backupNotice?.let { Text(it) }
        }
    }
}

@Composable
private fun BackupField(
    label: String,
    value: String,
    enabled: Boolean,
    keyboardType: KeyboardType = KeyboardType.Text,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        singleLine = true,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
    )
}
