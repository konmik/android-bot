package com.zoffl.mybot.ui.settings.screencredential

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialDraft


@Composable
internal fun ScreenCredentialScreen(save: suspend (ScreenCredentialDraft) -> Unit, remove: suspend () -> Unit,
    service: AppStateService = koinInject(), model: ScreenCredentialViewModel = viewModel { ScreenCredentialViewModel(service) }) {
    val input = remember { TextFieldState() }
    val appState by model.appState.collectAsState()
    val state by model.state.collectAsState()
    val status = appState.credentialStatus
    val kind = state.kind
    val busy = state.busy
    val message = state.message
    fun clear() { input.edit { replace(0, length, "") } }
    ProtectCredentialEditor(::clear)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Save your phone's screen PIN or password so scheduled actions can unlock the screen.")
        Text(when (status) {
            CredentialStatus.Loading -> "Loading screen credential..."
            CredentialStatus.Missing -> "No screen credential saved."
            is CredentialStatus.Stored -> when (status.kind) {
                CredentialKind.Pin -> "PIN saved."
                CredentialKind.Password -> "Password saved."
                CredentialKind.None -> "No PIN or password needed."
            }
            is CredentialStatus.NeedsAttention -> "Unlock was not confirmed. Save your screen credential again."
        })
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilterChip(selected = kind == CredentialKind.Pin, onClick = { model.selectKind(CredentialKind.Pin); clear() }, label = { Text("PIN") }, enabled = !busy)
            FilterChip(selected = kind == CredentialKind.Password, onClick = { model.selectKind(CredentialKind.Password); clear() }, label = { Text("Password") }, enabled = !busy)
        }
        FilterChip(selected = kind == CredentialKind.None, onClick = { model.selectKind(CredentialKind.None); clear() },
            label = { Text("there is no PIN or password") }, enabled = !busy)
        if (kind != CredentialKind.None) {
            Text(if (kind == CredentialKind.Pin) "Screen PIN" else "Screen password")
            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                CompositionLocalProvider(LocalAutofillManager provides null) {
                    BasicSecureTextField(
                        state = input,
                        modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("screen-credential-input")
                            .onFocusChanged { if (it.isFocused) model.beginEdit() },
                        enabled = !busy,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
                            keyboardType = if (kind == CredentialKind.Pin) KeyboardType.NumberPassword else KeyboardType.Password),
                        textObfuscationMode = TextObfuscationMode.Hidden,
                    )
                }
            }
        }
        message?.let { Text(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(enabled = !busy && (kind == CredentialKind.None || input.text.length in 4..64), onClick = {
                val chars = input.text.toString().toCharArray()
                val draft = ScreenCredentialDraft(kind, chars)
                chars.fill('\u0000')
                clear()
                model.save(draft, save)
            }) { Text("Save") }
            TextButton(enabled = !busy && status != CredentialStatus.Missing && status != CredentialStatus.Loading, onClick = {
                clear()
                model.remove(remove)
            }) { Text("Remove") }
        }
    }
}
