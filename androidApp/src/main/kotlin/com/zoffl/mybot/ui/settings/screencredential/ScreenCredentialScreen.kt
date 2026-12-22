package com.zoffl.mybot.ui.settings.screencredential

import androidx.annotation.StringRes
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.fold
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private data class ScreenLockChoice(
    val kind: CredentialKind,
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int,
)

private enum class ScreenCredentialAction { Saving, Removing }

private val screenLockChoices = listOf(
    ScreenLockChoice(CredentialKind.Pin, R.string.screen_credential_choice_pin_title, R.string.screen_credential_choice_pin_summary),
    ScreenLockChoice(CredentialKind.Password, R.string.screen_credential_choice_password_title, R.string.screen_credential_choice_password_summary),
    ScreenLockChoice(CredentialKind.None, R.string.screen_credential_choice_none_title, R.string.screen_credential_choice_none_summary),
)

private fun defaultCredentialKind(status: ScreenCredentialUiState): CredentialKind =
    if (status is ScreenCredentialUiState.Saved) status.kind else fallbackCredentialKind(status)

private fun fallbackCredentialKind(status: ScreenCredentialUiState): CredentialKind =
    if (status is ScreenCredentialUiState.NeedsAttention) needsAttentionCredentialKind(status) else CredentialKind.Pin

private fun needsAttentionCredentialKind(status: ScreenCredentialUiState.NeedsAttention): CredentialKind =
    status.kind ?: CredentialKind.Pin

@StringRes
private fun savedCredentialMessageRes(kind: CredentialKind): Int = when (kind) {
    CredentialKind.Pin -> R.string.screen_credential_status_pin_saved
    CredentialKind.Password -> R.string.screen_credential_status_password_saved
    CredentialKind.None -> R.string.screen_credential_status_none_saved
}

@StringRes
private fun credentialStatusMessageRes(status: ScreenCredentialUiState): Int? = when (status) {
    ScreenCredentialUiState.Loading -> null
    ScreenCredentialUiState.NotSetUp -> R.string.screen_credential_status_none
    is ScreenCredentialUiState.Saved -> savedCredentialMessageRes(status.kind)
    is ScreenCredentialUiState.NeedsAttention -> R.string.screen_credential_status_unconfirmed
}

private fun isCredentialInputValid(kind: CredentialKind, inputLength: Int): Boolean =
    kind == CredentialKind.None || (inputLength >= 4 && inputLength <= 64)

private fun canSaveCredential(busy: Boolean, kind: CredentialKind, inputLength: Int): Boolean =
    !busy && isCredentialInputValid(kind, inputLength)

@Composable
fun ScreenCredentialScreen(
    model: ScreenCredentialViewModel = koinViewModel(),
) {
    val input = remember { TextFieldState() }
    val focus = LocalFocusManager.current
    val status by model.state.collectAsState()
    var selectedKind by remember { mutableStateOf<CredentialKind?>(null) }
    var activeAction by remember { mutableStateOf<ScreenCredentialAction?>(null) }
    var messageRes by remember { mutableStateOf<Int?>(null) }
    val busy = activeAction != null
    val scope = rememberCoroutineScope()
    val kind = selectedKind ?: defaultCredentialKind(status)
    val feedback = remember { BringIntoViewRequester() }
    fun clear() { input.edit { replace(0, length, "") } }
    fun runCredentialAction(actionKind: ScreenCredentialAction, action: suspend () -> Result<Int, Int>) {
        if (busy) return
        clear()
        focus.clearFocus()
        activeAction = actionKind
        messageRes = null
        scope.launch {
            try {
                messageRes = action().fold({ it }, { it })
            } finally {
                activeAction = null
            }
            if (messageRes != null) {
                withFrameNanos { }
                feedback.bringIntoView()
            }
        }
    }
    ProtectCredentialEditor(::clear)
    SettingsPage(SettingsDestination.ScreenCredential(), loading = status is ScreenCredentialUiState.Loading) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                    .padding(top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    ScreenLockIntroHeader()
                    ScreenLockChoiceList(
                        kind = kind,
                        busy = busy,
                        onSelect = { nextKind ->
                            selectedKind = nextKind
                            clear()
                        },
                    )
                    HorizontalDivider(
                        Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    ScreenCredentialInputSection(
                        kind = kind,
                        input = input,
                        busy = busy,
                        onFocusSelected = { if (selectedKind == null) selectedKind = kind },
                    )
                }
                ScreenCredentialFooter(
                    status = status,
                    kind = kind,
                    inputLength = input.text.length,
                    activeAction = activeAction,
                    messageRes = messageRes,
                    feedback = feedback,
                    onRemove = { runCredentialAction(ScreenCredentialAction.Removing) { model.remove() } },
                    onSave = {
                        val secret = input.text.toString()
                        runCredentialAction(ScreenCredentialAction.Saving) { model.save(kind, secret) }
                    },
                )
            }
        }
    }
}

@Composable
private fun ScreenLockIntroHeader() {
    Text(
        stringResource(R.string.screen_credential_intro, BuildConfig.APP_NAME),
        modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        stringResource(R.string.screen_credential_section_lock),
        modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun ScreenLockChoiceList(
    kind: CredentialKind,
    busy: Boolean,
    onSelect: (CredentialKind) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        for (choice in screenLockChoices) {
            ScreenLockChoiceRow(
                choice = choice,
                selected = kind == choice.kind,
                enabled = !busy,
                onSelect = { onSelect(choice.kind) },
            )
        }
    }
}

@Composable
private fun ScreenLockChoiceRow(
    choice: ScreenLockChoice,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(choice.titleRes), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(choice.summaryRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ScreenCredentialInputSection(
    kind: CredentialKind,
    input: TextFieldState,
    busy: Boolean,
    onFocusSelected: () -> Unit,
) {
    if (kind == CredentialKind.None) {
        NoCredentialNotice()
    } else {
        CredentialSecretField(
            kind = kind,
            input = input,
            busy = busy,
            onFocusSelected = onFocusSelected,
        )
    }
}

@Composable
private fun NoCredentialNotice() {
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
            stringResource(R.string.screen_credential_no_credential_notice),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CredentialSecretField(
    kind: CredentialKind,
    input: TextFieldState,
    busy: Boolean,
    onFocusSelected: () -> Unit,
) {
    Column(
        Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(if (kind == CredentialKind.Pin) R.string.screen_credential_input_pin else R.string.screen_credential_input_password),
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
                        .onFocusChanged { if (it.isFocused) onFocusSelected() },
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
            stringResource(
                if (kind == CredentialKind.Pin) R.string.screen_credential_input_pin_supporting
                else R.string.screen_credential_input_password_supporting,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ScreenCredentialFooter(
    status: ScreenCredentialUiState,
    kind: CredentialKind,
    inputLength: Int,
    activeAction: ScreenCredentialAction?,
    @StringRes messageRes: Int?,
    feedback: BringIntoViewRequester,
    onRemove: () -> Unit,
    onSave: () -> Unit,
) {
    val busy = activeAction != null
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.bringIntoViewRequester(feedback), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                credentialStatusMessageRes(status)?.let { stringResource(it) }.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            messageRes?.let { feedbackMessageRes ->
                Text(stringResource(feedbackMessageRes), style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (status !is ScreenCredentialUiState.NotSetUp && status !is ScreenCredentialUiState.Loading) {
                AppOutlinedButton(enabled = !busy, onClick = onRemove) {
                    LoadingButtonContent(activeAction == ScreenCredentialAction.Removing) { Text(stringResource(R.string.common_remove)) }
                }
            }
            Button(
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(28.dp),
                enabled = canSaveCredential(busy, kind, inputLength),
                onClick = onSave,
            ) { LoadingButtonContent(activeAction == ScreenCredentialAction.Saving) { Text(stringResource(R.string.common_save)) } }
        }
    }
}
