package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.zoffl.mybot.settings.validDeepSeekKey

private enum class SettingsPhase { Loading, Editing, Saving }

@Composable
internal fun SettingsScreen(
    loadKey: suspend () -> String,
    saveKey: suspend (String) -> Unit,
    onSaving: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSaved: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var phase by remember { mutableStateOf(SettingsPhase.Loading) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        try {
            draft = loadKey()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "Could not load the API key."
        } finally {
            phase = SettingsPhase.Editing
        }
    }
    Scaffold(modifier = Modifier.imePadding()) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TextButton(onClick = onCancel, enabled = phase != SettingsPhase.Saving) { Text("Back") }
            Text("Settings", style = MaterialTheme.typography.headlineMedium)
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it; error = null },
                label = { Text("DeepSeek API key") },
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
                        if (!validDeepSeekKey(key)) {
                            error = "Enter a valid DeepSeek API key."
                        } else {
                            phase = SettingsPhase.Saving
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
                ) { Text(if (phase == SettingsPhase.Saving) "Saving…" else "Save") }
                TextButton(onClick = onCancel, enabled = phase != SettingsPhase.Saving) { Text("Cancel") }
            }
        }
    }
}
