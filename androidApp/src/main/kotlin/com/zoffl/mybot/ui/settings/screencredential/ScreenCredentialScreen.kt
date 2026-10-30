package com.zoffl.mybot.ui.settings.screencredential

import com.zoffl.mybot.ui.settings.SettingsDestination

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import com.zoffl.mybot.BuildConfig
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialDraft
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import com.zoffl.mybot.settings.ScreenCredentialSettings

private data class ScreenLockChoice(val kind: CredentialKind, val title: String, val summary: String)

private val screenLockChoices = listOf(
    ScreenLockChoice(CredentialKind.Pin, "PIN", "Numbers only"),
    ScreenLockChoice(CredentialKind.Password, "Password", "Letters, numbers and symbols"),
    ScreenLockChoice(CredentialKind.None, "there is no PIN or password", "Wake the screen without a credential"),
)

@Composable
fun ScreenCredentialScreen(
    credentials: ScreenCredentialSettings = koinInject(),
    service: AppStateService = koinInject(), model: ScreenCredentialViewModel = koinViewModel(parameters = { parametersOf(service, credentials) })) {
    val input = remember { TextFieldState() }
    val focus = LocalFocusManager.current
    val state by model.state.collectAsState()
    val status = state.credentialStatus
    val kind = state.kind
    val busy = state.busy
    val feedback = remember { BringIntoViewRequester() }
    LaunchedEffect(state.message) {
        if (state.message != null) {
            withFrameNanos { }
            feedback.bringIntoView()
        }
    }
    fun clear() { input.edit { replace(0, length, "") } }
    ProtectCredentialEditor(::clear)
    SettingsPage(SettingsDestination.ScreenCredential(), loading = status == CredentialStatus.Loading || busy) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                    .padding(top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        "Choose the screen lock already set on your phone. ${BuildConfig.APP_NAME} uses it when waking the screen.",
                        modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("Screen lock", modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp),
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Column(Modifier.selectableGroup()) {
                        screenLockChoices.forEach { choice ->
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp)
                                    .selectable(selected = kind == choice.kind, enabled = !busy, role = Role.RadioButton,
                                        onClick = { model.selectKind(choice.kind); clear() })
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = kind == choice.kind, onClick = null, enabled = !busy)
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(choice.title, style = MaterialTheme.typography.bodyLarge)
                                    Text(choice.summary, style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant)
                    if (kind == CredentialKind.None) {
                        Row(Modifier.padding(horizontal = 24.dp).padding(top = 8.dp, bottom = 24.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Your phone can be woken without entering a PIN or password.",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (kind == CredentialKind.Pin) "Screen PIN" else "Screen password",
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Surface(shape = MaterialTheme.shapes.extraSmall, color = MaterialTheme.colorScheme.surfaceContainer,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
                                CompositionLocalProvider(LocalAutofillManager provides null) {
                                    BasicSecureTextField(
                                        state = input,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(16.dp)
                                            .testTag("screen-credential-input").onFocusChanged { if (it.isFocused) model.beginEdit() },
                                        enabled = !busy,
                                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
                                            keyboardType = if (kind == CredentialKind.Pin) KeyboardType.NumberPassword else KeyboardType.Password),
                                        textObfuscationMode = TextObfuscationMode.Hidden,
                                    )
                                }
                            }
                            Text("Enter 4 to 64 characters.", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.bringIntoViewRequester(feedback), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(when (status) {
                            CredentialStatus.Loading -> ""
                            CredentialStatus.Missing -> "No screen unlock method saved."
                            is CredentialStatus.Stored -> when (status.kind) {
                                CredentialKind.Pin -> "PIN saved."
                                CredentialKind.Password -> "Password saved."
                                CredentialKind.None -> "No PIN or password needed."
                            }
                            is CredentialStatus.NeedsAttention -> "Unlock was not confirmed. Save your screen credential again."
                        }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        state.message?.let { message ->
                            Text(message, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically) {
                        if (status != CredentialStatus.Missing && status != CredentialStatus.Loading) {
                            TextButton(enabled = !busy, onClick = { clear(); focus.clearFocus(); model.remove() }) { Text("Remove") }
                        }
                        Button(modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(28.dp),
                            enabled = !busy && (kind == CredentialKind.None || input.text.length in 4..64), onClick = {
                            val chars = input.text.toString().toCharArray()
                            val draft = ScreenCredentialDraft(kind, chars)
                            chars.fill('\u0000')
                            clear()
                            focus.clearFocus()
                            model.save(draft)
                        }) { Text("Save") }
                    }
                }
            }
        }
    }
}
