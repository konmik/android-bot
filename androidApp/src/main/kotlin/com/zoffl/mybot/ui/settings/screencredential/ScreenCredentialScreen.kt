package com.zoffl.mybot.ui.settings.screencredential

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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.util.fold
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private data class ScreenLockChoice(val kind: CredentialKind, val title: String, val summary: String)

private val screenLockChoices = listOf(
    ScreenLockChoice(CredentialKind.Pin, "PIN", "Numbers only"),
    ScreenLockChoice(CredentialKind.Password, "Password", "Letters, numbers and symbols"),
    ScreenLockChoice(CredentialKind.None, "there is no PIN or password", "Wake the screen without a credential"),
)

private fun defaultCredentialKind(status: ScreenCredentialUiState): CredentialKind = when (status) {
    is ScreenCredentialUiState.Saved -> status.kind
    is ScreenCredentialUiState.NeedsAttention -> status.kind ?: CredentialKind.Pin
    ScreenCredentialUiState.Loading, ScreenCredentialUiState.NotSetUp -> CredentialKind.Pin
}

@Composable
fun ScreenCredentialScreen(
    model: ScreenCredentialViewModel = koinViewModel(),
) {
    val input = remember { TextFieldState() }
    val focus = LocalFocusManager.current
    val status by model.state.collectAsState()
    var selectedKind by remember { mutableStateOf<CredentialKind?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val kind = selectedKind ?: defaultCredentialKind(status)
    val feedback = remember { BringIntoViewRequester() }
    fun clear() { input.edit { replace(0, length, "") } }
    ProtectCredentialEditor(::clear)
    SettingsPage(SettingsDestination.ScreenCredential(), loading = status is ScreenCredentialUiState.Loading || busy) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                    .padding(top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        "Choose the screen lock already set on your phone. ${BuildConfig.APP_NAME} uses it when waking the screen.",
                        modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "Screen lock",
                        modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Column(Modifier.selectableGroup()) {
                        screenLockChoices.forEach { choice ->
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp)
                                    .selectable(
                                        selected = kind == choice.kind,
                                        enabled = !busy,
                                        role = Role.RadioButton,
                                        onClick = { selectedKind = choice.kind; clear() },
                                    )
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(20.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = kind == choice.kind, onClick = null, enabled = !busy)
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(choice.title, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        choice.summary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(
                        Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    if (kind == CredentialKind.None) {
                        Row(
                            Modifier.padding(horizontal = 24.dp).padding(top = 8.dp, bottom = 24.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "Your phone can be woken without entering a PIN or password.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Column(
                            Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                if (kind == CredentialKind.Pin) "Screen PIN" else "Screen password",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                shape = MaterialTheme.shapes.extraSmall,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            ) {
                                CompositionLocalProvider(LocalAutofillManager provides null) {
                                    BasicSecureTextField(
                                        state = input,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(16.dp)
                                            .testTag("screen-credential-input")
                                            .onFocusChanged { if (it.isFocused && selectedKind == null) selectedKind = kind },
                                        enabled = !busy,
                                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                                        keyboardOptions = KeyboardOptions(
                                            autoCorrectEnabled = false,
                                            keyboardType = if (kind == CredentialKind.Pin) KeyboardType.NumberPassword else KeyboardType.Password,
                                        ),
                                        textObfuscationMode = TextObfuscationMode.Hidden,
                                    )
                                }
                            }
                            Text(
                                "Enter 4 to 64 characters.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.bringIntoViewRequester(feedback), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(
                            when (val current = status) {
                                ScreenCredentialUiState.Loading -> ""
                                ScreenCredentialUiState.NotSetUp -> "No screen unlock method saved."
                                is ScreenCredentialUiState.Saved -> when (current.kind) {
                                    CredentialKind.Pin -> "PIN saved."
                                    CredentialKind.Password -> "Password saved."
                                    CredentialKind.None -> "No PIN or password needed."
                                }
                                is ScreenCredentialUiState.NeedsAttention -> "Unlock was not confirmed. Save your screen credential again."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        message?.let { feedbackMessage ->
                            Text(feedbackMessage, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (status !is ScreenCredentialUiState.NotSetUp && status !is ScreenCredentialUiState.Loading) {
                            AppOutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    if (busy) return@AppOutlinedButton
                                    clear()
                                    focus.clearFocus()
                                    busy = true
                                    message = null
                                    scope.launch {
                                        try {
                                            message = model.remove().fold({ it }, { it })
                                        } finally {
                                            busy = false
                                        }
                                        if (message != null) {
                                            withFrameNanos { }
                                            feedback.bringIntoView()
                                        }
                                    }
                                },
                            ) { Text("Remove") }
                        }
                        Button(
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(28.dp),
                            enabled = !busy && (kind == CredentialKind.None || input.text.length in 4..64),
                            onClick = {
                                if (busy) return@Button
                                val secret = input.text.toString()
                                clear()
                                focus.clearFocus()
                                busy = true
                                message = null
                                scope.launch {
                                    try {
                                        message = model.save(kind, secret).fold({ it }, { it })
                                    } finally {
                                        busy = false
                                    }
                                    if (message != null) {
                                        withFrameNanos { }
                                        feedback.bringIntoView()
                                    }
                                }
                            },
                        ) { Text("Save") }
                    }
                }
            }
        }
    }
}
