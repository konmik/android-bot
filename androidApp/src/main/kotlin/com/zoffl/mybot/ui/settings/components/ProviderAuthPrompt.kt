package com.zoffl.mybot.ui.settings.components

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
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthPrompt

@Composable
fun ProviderAuthPrompt(
    prompt: AuthPrompt,
    answer: String,
    onEdit: (String) -> Unit,
    onSubmit: () -> Unit,
    onChoose: (String) -> Unit,
    label: String = stringResource(R.string.provider_auth_response_label),
) {
    Text(prompt.message, style = MaterialTheme.typography.bodyMedium)
    if (prompt.type == "select") {
        prompt.options.forEach { option ->
            ProviderChoice(option.label) { onChoose(option.id) }
        }
    } else {
        val secret = prompt.type == "secret"
        OutlinedTextField(
            value = answer,
            onValueChange = onEdit,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(4.dp),
            label = { Text(label) },
            placeholder = { if (prompt.type != "manual_code") prompt.placeholder?.let { Text(it) } },
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            singleLine = true,
        )
    }
}
