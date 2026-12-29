package com.zoffl.android.bot.ui.settings.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.message

@Composable
fun ProviderAuthPrompt(
    prompt: AuthPrompt,
    answer: String,
    onEdit: (String) -> Unit,
    onSubmit: () -> Unit,
    onChoose: (String) -> Unit,
    label: String = stringResource(R.string.provider_auth_response_label),
    enabled: Boolean = true,
) {
    Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
    when (prompt) {
        is AuthPrompt.Select -> prompt.options.forEach { option ->
            ProviderChoice(option.label, enabled = enabled) { onChoose(option.id) }
        }
        is AuthPrompt.Input -> ProviderAuthInputField(prompt, answer, onEdit, onSubmit, label, enabled)
    }
}

@Composable
private fun ProviderAuthInputField(
    prompt: AuthPrompt.Input,
    answer: String,
    onEdit: (String) -> Unit,
    onSubmit: () -> Unit,
    label: String,
    enabled: Boolean,
) {
    if (prompt.kind == AuthInputKind.Secret) {
        SecretProviderAuthField(prompt, answer, onEdit, onSubmit, label, enabled)
    } else {
        PlainProviderAuthField(prompt, answer, onEdit, onSubmit, label, enabled)
    }
}

@Composable
private fun SecretProviderAuthField(
    prompt: AuthPrompt.Input,
    answer: String,
    onEdit: (String) -> Unit,
    onSubmit: () -> Unit,
    label: String,
    enabled: Boolean,
) {
    val state = remember(prompt) { TextFieldState(answer) }
    if (state.text.toString() != answer) {
        state.setTextAndPlaceCursorAtEnd(answer)
    }
    OutlinedSecureTextField(
        state = state,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        shape = RoundedCornerShape(4.dp),
        label = { Text(label) },
        placeholder = { prompt.placeholder?.let { Text(it) } },
        textObfuscationMode = TextObfuscationMode.Hidden,
        inputTransformation = { onEdit(asCharSequence().toString()) },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        onKeyboardAction = { if (enabled) onSubmit() },
    )
}

@Composable
private fun PlainProviderAuthField(
    prompt: AuthPrompt.Input,
    answer: String,
    onEdit: (String) -> Unit,
    onSubmit: () -> Unit,
    label: String,
    enabled: Boolean,
) {
    OutlinedTextField(
        value = answer,
        onValueChange = onEdit,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        shape = RoundedCornerShape(4.dp),
        label = { Text(label) },
        placeholder = { if (prompt.kind != AuthInputKind.ManualCode) prompt.placeholder?.let { Text(it) } },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { if (enabled) onSubmit() }),
        singleLine = true,
    )
}
