package com.zoffl.mybot.ui.settings.screencredential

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal expect fun ProtectCredentialEditor(onStop: () -> Unit)

@Composable
internal fun ScreenCredentialScreen(status: CredentialStatus, save: suspend (ScreenCredentialDraft) -> Unit, remove: suspend () -> Unit) {
    val input = remember { TextFieldState() }
    var kind by remember { mutableStateOf(CredentialKind.Pin) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun clear() { input.edit { replace(0, length, "") } }
    ProtectCredentialEditor(::clear)
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Save your phone's screen PIN or password so scheduled actions can unlock the screen.")
        Text(when (status) {
            CredentialStatus.Loading -> "Loading screen credential..."
            CredentialStatus.Missing -> "No screen credential saved."
            is CredentialStatus.Stored -> "${if (status.kind == CredentialKind.Pin) "PIN" else "Password"} saved."
            is CredentialStatus.NeedsAttention -> "Unlock was not confirmed. Save your screen credential again."
        })
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilterChip(selected = kind == CredentialKind.Pin, onClick = { kind = CredentialKind.Pin; clear() }, label = { Text("PIN") }, enabled = !busy)
            FilterChip(selected = kind == CredentialKind.Password, onClick = { kind = CredentialKind.Password; clear() }, label = { Text("Password") }, enabled = !busy)
        }
        Text(if (kind == CredentialKind.Pin) "Screen PIN" else "Screen password")
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHighest) {
            CompositionLocalProvider(LocalAutofillManager provides null) {
                BasicSecureTextField(
                    state = input,
                    modifier = Modifier.fillMaxWidth().padding(16.dp).testTag("screen-credential-input"),
                    enabled = !busy,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
                        keyboardType = if (kind == CredentialKind.Pin) KeyboardType.NumberPassword else KeyboardType.Password),
                    textObfuscationMode = TextObfuscationMode.Hidden,
                )
            }
        }
        message?.let { Text(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(enabled = !busy && input.text.length in 4..64, onClick = {
                val chars = input.text.toString().toCharArray()
                val draft = ScreenCredentialDraft(kind, chars)
                chars.fill('\u0000')
                clear()
                busy = true
                message = null
                scope.launch {
                    try { save(draft); message = "Screen credential saved." }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { message = "Could not save. Use a PIN with 4 to 64 digits or a password with supported keyboard characters." }
                    finally { draft.close(); busy = false }
                }
            }) { Text("Save") }
            TextButton(enabled = !busy && status != CredentialStatus.Missing && status != CredentialStatus.Loading, onClick = {
                clear()
                busy = true
                message = null
                scope.launch {
                    try { remove(); message = "Screen credential removed." }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { message = "Could not remove the screen credential." }
                    finally { busy = false }
                }
            }) { Text("Remove") }
        }
    }
}
