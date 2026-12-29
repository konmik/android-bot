package com.zoffl.android.bot.ui.settings.searchengine

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingButtonContent
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.util.UiText

fun resolveUseAsDefault(defaultState: DefaultEngineState, editedDefault: Boolean?): Boolean = when (defaultState) {
    DefaultEngineState.CurrentDefault, DefaultEngineState.FirstEngine -> true
    DefaultEngineState.Selectable -> editedDefault ?: false
    DefaultEngineState.Unavailable -> false
}

fun hasSearchEngineChanges(
    loaded: SearchEngineUiState.Loaded,
    apiKey: String,
    editedDefault: Boolean?,
): Boolean = apiKey != loaded.savedKey || isDefaultSelectionChanged(loaded.defaultState, editedDefault)

private fun isDefaultSelectionChanged(defaultState: DefaultEngineState, editedDefault: Boolean?): Boolean =
    defaultState is DefaultEngineState.Selectable && editedDefault == true

@StringRes
private fun defaultEngineDescriptionRes(defaultState: DefaultEngineState): Int = when (defaultState) {
    DefaultEngineState.CurrentDefault -> R.string.search_engine_default_current
    DefaultEngineState.FirstEngine -> R.string.search_engine_default_first
    DefaultEngineState.Selectable, DefaultEngineState.Unavailable -> R.string.search_engine_default_hint
}

@Composable
fun SearchEngineScreenBody(
    insets: PaddingValues,
    state: SearchEngineUiState,
    editedApiKey: String?,
    editedDefault: Boolean?,
    saveError: UiText?,
    busy: Boolean,
    keyVisible: Boolean,
    onApiKeyChange: (String) -> Unit,
    onToggleKeyVisibility: () -> Unit,
    onToggleDefault: (Boolean) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        when (state) {
            SearchEngineUiState.Loading -> Unit
            is SearchEngineUiState.Failed -> {
                Text(state.error.asString(), color = MaterialTheme.colorScheme.error)
            }
            is SearchEngineUiState.Loaded -> {
                val apiKey = editedApiKey ?: state.savedKey
                val useAsDefault = resolveUseAsDefault(state.defaultState, editedDefault)
                Text(state.engine.displayName, style = MaterialTheme.typography.headlineMedium)
                SearchEngineApiKeySection(
                    engine = state.engine,
                    apiKey = apiKey,
                    keyVisible = keyVisible,
                    busy = busy,
                    onApiKeyChange = onApiKeyChange,
                    onToggleKeyVisibility = onToggleKeyVisibility,
                )
                SearchEngineDefaultToggle(
                    defaultState = state.defaultState,
                    useAsDefault = useAsDefault,
                    busy = busy,
                    onToggle = onToggleDefault,
                )
                saveError?.let { error ->
                    Text(error.asString(), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
fun SearchEngineBottomBar(
    loaded: SearchEngineUiState.Loaded?,
    busy: Boolean,
    mutating: Boolean,
    saving: Boolean,
    onRequestDelete: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (loaded?.deleteDescription != null) {
            AppOutlinedButton(
                onClick = onRequestDelete,
                enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(24.dp),
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) { Text(stringResource(R.string.search_engine_delete)) }
        }
        Spacer(Modifier.weight(1f))
        AppOutlinedButton(
            onClick = onCancel,
            enabled = !mutating,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = RoundedCornerShape(24.dp),
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) { Text(stringResource(R.string.common_cancel)) }
        Button(
            onClick = onSave,
            enabled = !busy && loaded != null,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = RoundedCornerShape(24.dp),
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) { LoadingButtonContent(saving) { Text(stringResource(R.string.common_save)) } }
    }
}

@Composable
private fun SearchEngineApiKeySection(
    engine: SearchEngine,
    apiKey: String,
    keyVisible: Boolean,
    busy: Boolean,
    onApiKeyChange: (String) -> Unit,
    onToggleKeyVisibility: () -> Unit,
) {
    if (engine.hasApiKey) {
        SearchEngineApiKeyField(
            requiresKey = engine.requiresKey,
            apiKey = apiKey,
            keyVisible = keyVisible,
            busy = busy,
            onApiKeyChange = onApiKeyChange,
            onToggleKeyVisibility = onToggleKeyVisibility,
        )
    } else {
        Text(stringResource(R.string.search_engine_no_key_support), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            stringResource(R.string.search_engine_rate_limit_notice),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SearchEngineApiKeyField(
    requiresKey: Boolean,
    apiKey: String,
    keyVisible: Boolean,
    busy: Boolean,
    onApiKeyChange: (String) -> Unit,
    onToggleKeyVisibility: () -> Unit,
) {
    val textState = remember { TextFieldState(apiKey) }
    if (textState.text.toString() != apiKey) {
        textState.setTextAndPlaceCursorAtEnd(apiKey)
    }
    OutlinedSecureTextField(
        state = textState,
        label = { Text(stringResource(R.string.common_api_key)) },
        supportingText = if (!requiresKey) ({ Text(stringResource(R.string.search_engine_optional)) }) else null,
        textObfuscationMode = if (keyVisible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        inputTransformation = { onApiKeyChange(asCharSequence().toString()) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        trailingIcon = {
            AppIconButton(onClick = onToggleKeyVisibility, enabled = !busy) {
                Icon(
                    painterResource(R.drawable.ic_search_key_visibility),
                    stringResource(if (keyVisible) R.string.search_engine_hide_api_key else R.string.search_engine_show_api_key),
                )
            }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SearchEngineDefaultToggle(
    defaultState: DefaultEngineState,
    useAsDefault: Boolean,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val selectable = !busy && defaultState is DefaultEngineState.Selectable
    Surface(
        modifier = Modifier.toggleable(
            value = useAsDefault,
            enabled = selectable,
            role = Role.Switch,
            onValueChange = { value -> if (selectable) onToggle(value) },
        ),
        shape = RoundedCornerShape(24.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.search_engine_default_toggle), Modifier.weight(1f))
            Switch(checked = useAsDefault, onCheckedChange = null, enabled = selectable)
        }
    }
    Text(
        stringResource(defaultEngineDescriptionRes(defaultState)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
