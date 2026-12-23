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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import org.koin.compose.viewmodel.koinViewModel

private data class ScreenLockChoice(
    val kind: CredentialKind,
    @StringRes val titleRes: Int,
    @StringRes val summaryRes: Int,
)

private val screenLockChoices = listOf(
    ScreenLockChoice(CredentialKind.Pin, R.string.screen_credential_choice_pin_title, R.string.screen_credential_choice_pin_summary),
    ScreenLockChoice(CredentialKind.Password, R.string.screen_credential_choice_password_title, R.string.screen_credential_choice_password_summary),
    ScreenLockChoice(CredentialKind.None, R.string.screen_credential_choice_none_title, R.string.screen_credential_choice_none_summary),
)

private fun isCredentialInputValid(kind: CredentialKind, inputLength: Int): Boolean =
    kind == CredentialKind.None || (inputLength >= 4 && inputLength <= 64)

private fun canSaveCredential(busy: Boolean, kind: CredentialKind, inputLength: Int): Boolean =
    !busy && isCredentialInputValid(kind, inputLength)

@Composable
fun ScreenCredentialScreen(
    model: ScreenCredentialViewModel = koinViewModel(),
) {
    val input = remember { TextFieldState() }
    val state by model.state.collectAsState()
    fun clear() { input.edit { replace(0, length, "") } }
    ProtectCredentialEditor(::clear)
    SettingsPage(SettingsDestination.ScreenCredential(), loading = state is ScreenCredentialUiState.Loading) {
        when (val current = state) {
            ScreenCredentialUiState.Loading -> Unit
            is ScreenCredentialUiState.Ready -> ScreenCredentialReadyContent(
                state = current,
                input = input,
                onClearInput = ::clear,
                onSelectKind = model::selectKind,
                onSave = model::save,
                onRemove = model::remove,
            )
        }
    }
}

@Composable
private fun ScreenCredentialReadyContent(
    state: ScreenCredentialUiState.Ready,
    input: TextFieldState,
    onClearInput: () -> Unit,
    onSelectKind: (CredentialKind) -> Unit,
    onSave: (String) -> Unit,
    onRemove: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val feedback = remember { BringIntoViewRequester() }
    val busy = state.activeAction != null
    LaunchedEffect(state.feedbackMessageRes) {
        if (state.feedbackMessageRes != null) {
            withFrameNanos { }
            feedback.bringIntoView()
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                .padding(top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                ScreenLockIntroHeader()
                ScreenLockChoiceList(
                    kind = state.selectedKind,
                    busy = busy,
                    onSelect = { nextKind ->
                        onSelectKind(nextKind)
                        onClearInput()
                    },
                )
                HorizontalDivider(
                    Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                ScreenCredentialInputSection(
                    kind = state.selectedKind,
                    input = input,
                    busy = busy,
                )
            }
            ScreenCredentialFooter(
                state = state,
                inputLength = input.text.length,
                feedback = feedback,
                onRemove = {
                    if (!busy) {
                        onClearInput()
                        focus.clearFocus()
                        onRemove()
                    }
                },
                onSave = {
                    if (!busy) {
                        val secret = input.text.toString()
                        onClearInput()
                        focus.clearFocus()
                        onSave(secret)
                    }
                },
            )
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
) {
    if (kind == CredentialKind.None) {
        NoCredentialNotice()
    } else {
        CredentialSecretField(
            kind = kind,
            input = input,
            busy = busy,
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
                        .testTag("screen-credential-input"),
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
    state: ScreenCredentialUiState.Ready,
    inputLength: Int,
    feedback: BringIntoViewRequester,
    onRemove: () -> Unit,
    onSave: () -> Unit,
) {
    val busy = state.activeAction != null
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.bringIntoViewRequester(feedback), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(
                stringResource(state.statusMessageRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.feedbackMessageRes?.let { feedbackMessageRes ->
                Text(stringResource(feedbackMessageRes), style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.canRemove) {
                AppOutlinedButton(enabled = !busy, onClick = onRemove) {
                    LoadingButtonContent(state.activeAction == ScreenCredentialAction.Removing) { Text(stringResource(R.string.common_remove)) }
                }
            }
            Button(
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(28.dp),
                enabled = canSaveCredential(busy, state.selectedKind, inputLength),
                onClick = onSave,
            ) { LoadingButtonContent(state.activeAction == ScreenCredentialAction.Saving) { Text(stringResource(R.string.common_save)) } }
        }
    }
}
