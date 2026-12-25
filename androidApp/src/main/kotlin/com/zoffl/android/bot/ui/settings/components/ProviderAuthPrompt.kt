package com.zoffl.android.bot.ui.settings.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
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
        is AuthPrompt.Input -> {
            val secret = prompt.kind == AuthInputKind.Secret
            OutlinedTextField(
                value = answer,
                onValueChange = onEdit,
                modifier = Modifier.fillMaxWidth(),
                enabled = enabled,
                shape = RoundedCornerShape(4.dp),
                label = { Text(label) },
                placeholder = { if (prompt.kind != AuthInputKind.ManualCode) prompt.placeholder?.let { Text(it) } },
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { if (enabled) onSubmit() }),
                singleLine = true,
            )
        }
    }
}
