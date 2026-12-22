package com.zoffl.mybot.ui.settings.searchengine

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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.util.UiText

data class SearchEngineFormState(
    val loaded: SearchEngineUiState.Loaded?,
    val loading: Boolean,
    val busy: Boolean,
    val apiKey: String,
    val useAsDefault: Boolean,
    val hasChanges: Boolean,
    val message: UiText?,
    val deleteDescription: UiText?,
)

private fun failedSearchError(state: SearchEngineUiState): UiText? =
    if (state is SearchEngineUiState.Failed) state.error else null

private fun deleteDescriptionOf(loaded: SearchEngineUiState.Loaded?): UiText? =
    loaded?.deleteDescription

private fun resolveApiKey(loaded: SearchEngineUiState.Loaded?, editedApiKey: String?): String =
    editedApiKey ?: loaded?.savedKey.orEmpty()

private fun resolveUseAsDefault(loaded: SearchEngineUiState.Loaded?, editedDefault: Boolean?): Boolean =
    editedDefault ?: (loaded != null && loaded.savedDefault)

private fun hasFormChanges(
    loaded: SearchEngineUiState.Loaded?,
    apiKey: String,
    useAsDefault: Boolean,
): Boolean = loaded != null && (apiKey != loaded.savedKey || useAsDefault != loaded.savedDefault)

fun resolveSearchEngineForm(
    state: SearchEngineUiState,
    editedApiKey: String?,
    editedDefault: Boolean?,
    saving: Boolean,
    actionError: UiText?,
): SearchEngineFormState {
    val loaded = state as? SearchEngineUiState.Loaded
    val loading = state is SearchEngineUiState.Loading
    val apiKey = resolveApiKey(loaded, editedApiKey)
    val useAsDefault = resolveUseAsDefault(loaded, editedDefault)
    return SearchEngineFormState(
        loaded = loaded,
        loading = loading,
        busy = loading || saving,
        apiKey = apiKey,
        useAsDefault = useAsDefault,
        hasChanges = hasFormChanges(loaded, apiKey, useAsDefault),
        message = actionError ?: failedSearchError(state),
        deleteDescription = deleteDescriptionOf(loaded),
    )
}

private fun isDefaultEngineSelectable(loaded: SearchEngineUiState.Loaded, busy: Boolean): Boolean =
    !busy && loaded.defaultEngine != loaded.engineId && loaded.engineIds.isNotEmpty()

@StringRes
private fun defaultEngineDescriptionRes(loaded: SearchEngineUiState.Loaded): Int = when {
    loaded.defaultEngine == loaded.engineId -> R.string.search_engine_default_current
    loaded.engineIds.isEmpty() -> R.string.search_engine_default_first
    else -> R.string.search_engine_default_hint
}

@Composable
fun SearchEngineScreenBody(
    insets: PaddingValues,
    form: SearchEngineFormState,
    keyVisible: Boolean,
    onApiKeyChange: (String) -> Unit,
    onToggleKeyVisibility: () -> Unit,
    onToggleDefault: (Boolean) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        SearchEngineLoadedContent(form.loaded, form, keyVisible, onApiKeyChange, onToggleKeyVisibility, onToggleDefault)
        SearchEngineMessageText(form.message)
    }
}

@Composable
private fun SearchEngineLoadedContent(
    loaded: SearchEngineUiState.Loaded?,
    form: SearchEngineFormState,
    keyVisible: Boolean,
    onApiKeyChange: (String) -> Unit,
    onToggleKeyVisibility: () -> Unit,
    onToggleDefault: (Boolean) -> Unit,
) {
    if (loaded == null) return
    Text(loaded.engine.displayName, style = MaterialTheme.typography.headlineMedium)
    SearchEngineApiKeySection(
        engine = loaded.engine,
        apiKey = form.apiKey,
        keyVisible = keyVisible,
        busy = form.busy,
        onApiKeyChange = onApiKeyChange,
        onToggleKeyVisibility = onToggleKeyVisibility,
    )
    SearchEngineDefaultToggle(
        loaded = loaded,
        useAsDefault = form.useAsDefault,
        busy = form.busy,
        onToggle = onToggleDefault,
    )
}

@Composable
private fun SearchEngineMessageText(message: UiText?) {
    if (message != null) Text(message.asString(), color = MaterialTheme.colorScheme.error)
}

@Composable
fun SearchEngineBottomBar(
    adding: Boolean,
    loaded: SearchEngineUiState.Loaded?,
    busy: Boolean,
    mutating: Boolean,
    saving: Boolean,
    onRequestDelete: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!adding && loaded != null) {
            AppOutlinedButton(
                onClick = { onRequestDelete(loaded.engine.displayName) },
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
    OutlinedTextField(
        value = apiKey,
        onValueChange = onApiKeyChange,
        label = { Text(stringResource(R.string.common_api_key)) },
        supportingText = if (!requiresKey) ({ Text(stringResource(R.string.search_engine_optional)) }) else null,
        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        trailingIcon = {
            AppIconButton(onClick = onToggleKeyVisibility, enabled = !busy) {
                Icon(
                    painterResource(R.drawable.ic_search_key_visibility),
                    stringResource(if (keyVisible) R.string.search_engine_hide_api_key else R.string.search_engine_show_api_key),
                )
            }
        },
        singleLine = true,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SearchEngineDefaultToggle(
    loaded: SearchEngineUiState.Loaded,
    useAsDefault: Boolean,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val selectable = isDefaultEngineSelectable(loaded, busy)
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
        stringResource(defaultEngineDescriptionRes(loaded)),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
