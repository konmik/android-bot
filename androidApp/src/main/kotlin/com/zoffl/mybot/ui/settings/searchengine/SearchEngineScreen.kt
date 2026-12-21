package com.zoffl.mybot.ui.settings.searchengine

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private sealed interface SearchEngineDialog {
    data object None : SearchEngineDialog
    data object Discard : SearchEngineDialog
    data class Delete(val engineName: String) : SearchEngineDialog
}

private data class SearchEngineFormState(
    val loaded: SearchEngineUiState.Loaded?,
    val loading: Boolean,
    val busy: Boolean,
    val apiKey: String,
    val useAsDefault: Boolean,
    val hasChanges: Boolean,
    val message: String?,
    val deleteDescription: String,
)

private fun failedSearchError(state: SearchEngineUiState): String? =
    if (state is SearchEngineUiState.Failed) state.error else null

private fun deleteDescriptionOf(loaded: SearchEngineUiState.Loaded?): String =
    if (loaded == null) "" else loaded.deleteDescription

private fun resolveApiKey(loaded: SearchEngineUiState.Loaded?, editedApiKey: String?): String =
    editedApiKey ?: loaded?.savedKey.orEmpty()

private fun resolveUseAsDefault(loaded: SearchEngineUiState.Loaded?, editedDefault: Boolean?): Boolean =
    editedDefault ?: (loaded != null && loaded.savedDefault)

private fun hasFormChanges(
    loaded: SearchEngineUiState.Loaded?,
    apiKey: String,
    useAsDefault: Boolean,
): Boolean = loaded != null && (apiKey != loaded.savedKey || useAsDefault != loaded.savedDefault)

private fun resolveSearchEngineForm(
    state: SearchEngineUiState,
    editedApiKey: String?,
    editedDefault: Boolean?,
    saving: Boolean,
    actionError: String?,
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

private fun defaultEngineDescription(loaded: SearchEngineUiState.Loaded): String = when {
    loaded.defaultEngine == loaded.engineId -> "This is your default engine. Select another engine to replace it."
    loaded.engineIds.isEmpty() -> "Your first engine will be selected as the default."
    else -> "When selected, this engine will be used for web searches."
}

private fun toggleKeyVisibility(visible: Boolean): Boolean = !visible

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchEngineScreen(
    destination: SettingsDestination.SearchEditor,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    model: SearchEngineViewModel = koinViewModel(
        key = "search-engine:${destination.engineId}:${destination.adding}",
        extras = viewModelArguments {
            putString("engine-id", destination.engineId)
            putBoolean("adding", destination.adding)
        },
    ),
) {
    val state by model.state.collectAsState()
    var editedApiKey by rememberSaveable { mutableStateOf<String?>(null) }
    var editedDefault by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var keyVisible by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var dialog by remember { mutableStateOf<SearchEngineDialog>(SearchEngineDialog.None) }
    val scope = rememberCoroutineScope()
    val form = resolveSearchEngineForm(state, editedApiKey, editedDefault, saving, actionError)
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher

    fun resetEditor() {
        editedApiKey = null
        editedDefault = null
        keyVisible = false
        dialog = SearchEngineDialog.None
    }

    fun applyFailure(error: String) {
        if (error.isNotEmpty()) actionError = error
    }

    fun handleBack() {
        if (saving) return
        if (form.hasChanges) {
            dialog = SearchEngineDialog.Discard
        } else {
            resetEditor()
            onBack()
        }
    }

    fun runSave() {
        if (form.busy || form.loaded == null) return
        saving = true
        actionError = null
        scope.launch {
            try {
                when (val result = model.save(form.apiKey, form.useAsDefault)) {
                    is Result.Success -> {
                        resetEditor()
                        onSaved()
                    }
                    is Result.Failure -> applyFailure(result.error)
                }
            } finally {
                saving = false
            }
        }
    }

    fun runDelete() {
        if (form.busy || state.adding) return
        saving = true
        actionError = null
        scope.launch {
            try {
                when (val result = model.delete()) {
                    is Result.Success -> {
                        resetEditor()
                        onSaved()
                    }
                    is Result.Failure -> applyFailure(result.error)
                }
            } finally {
                saving = false
            }
        }
    }

    BackHandler(enabled = saving || form.hasChanges) { handleBack() }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
                title = { Text(if (state.adding) "Add search engine" else "Edit search engine", fontSize = 22.sp) },
                navigationIcon = {
                    AppIconButton(onClick = { dispatcher.onBackPressed() }, enabled = !saving) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
                    }
                },
            )
        },
        bottomBar = {
            SearchEngineBottomBar(
                adding = state.adding,
                loaded = form.loaded,
                busy = form.busy,
                saving = saving,
                onRequestDelete = { engineName ->
                    if (!form.busy) {
                        actionError = null
                        dialog = SearchEngineDialog.Delete(engineName)
                    }
                },
                onCancel = { dispatcher.onBackPressed() },
                onSave = ::runSave,
            )
        },
    ) { insets ->
        SearchEngineScreenBody(
            insets = insets,
            form = form,
            keyVisible = keyVisible,
            saving = saving,
            dialog = dialog,
            onApiKeyChange = { value ->
                if (!form.busy) {
                    editedApiKey = value
                    actionError = null
                }
            },
            onToggleKeyVisibility = { if (!saving) keyVisible = toggleKeyVisibility(keyVisible) },
            onToggleDefault = { value ->
                editedDefault = value
                actionError = null
            },
        )
    }
    SearchEngineDialogHost(
        dialog = dialog,
        deleteDescription = form.deleteDescription,
        message = form.message,
        busy = form.busy,
        saving = saving,
        onDismiss = { if (!saving) dialog = SearchEngineDialog.None },
        onCancelDialog = { dialog = SearchEngineDialog.None },
        onConfirmDiscard = {
            resetEditor()
            onBack()
        },
        onConfirmDelete = ::runDelete,
    )
}

@Composable
private fun SearchEngineScreenBody(
    insets: PaddingValues,
    form: SearchEngineFormState,
    keyVisible: Boolean,
    saving: Boolean,
    dialog: SearchEngineDialog,
    onApiKeyChange: (String) -> Unit,
    onToggleKeyVisibility: () -> Unit,
    onToggleDefault: (Boolean) -> Unit,
) {
    Box(Modifier.fillMaxSize().padding(insets)) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            SearchEngineLoadedContent(form.loaded, form, keyVisible, onApiKeyChange, onToggleKeyVisibility, onToggleDefault)
            SearchEngineMessageText(form.message)
        }
        ContentReloadProgress(form.loading, Modifier.padding(horizontal = 24.dp))
        LoadingLayer(isInlineSaveProgressVisible(saving, dialog), Modifier.fillMaxWidth().align(Alignment.TopCenter))
    }
}

private fun isInlineSaveProgressVisible(saving: Boolean, dialog: SearchEngineDialog): Boolean =
    if (saving) isNotDeleteDialog(dialog) else false

private fun isNotDeleteDialog(dialog: SearchEngineDialog): Boolean =
    dialog !is SearchEngineDialog.Delete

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
private fun SearchEngineMessageText(message: String?) {
    if (message != null) Text(message, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun SearchEngineBottomBar(
    adding: Boolean,
    loaded: SearchEngineUiState.Loaded?,
    busy: Boolean,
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
            ) { Text("Delete engine") }
        }
        Spacer(Modifier.weight(1f))
        AppOutlinedButton(
            onClick = onCancel,
            enabled = !saving,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = RoundedCornerShape(24.dp),
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) { Text("Cancel") }
        Button(
            onClick = onSave,
            enabled = !busy && loaded != null,
            modifier = Modifier.heightIn(min = 48.dp),
            shape = RoundedCornerShape(24.dp),
            contentPadding = PaddingValues(horizontal = 12.dp),
        ) { Text("Save") }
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
        Text("This engine does not support an API key.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "This engine may temporarily limit or block automated searches.",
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
        label = { Text("API key") },
        supportingText = if (!requiresKey) ({ Text("Optional") }) else null,
        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        trailingIcon = {
            AppIconButton(onClick = onToggleKeyVisibility, enabled = !busy) {
                Icon(
                    painterResource(R.drawable.ic_search_key_visibility),
                    if (keyVisible) "Hide API key" else "Show API key",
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
            Text("Select as default search engine", Modifier.weight(1f))
            Switch(checked = useAsDefault, onCheckedChange = null, enabled = selectable)
        }
    }
    Text(
        defaultEngineDescription(loaded),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SearchEngineDialogHost(
    dialog: SearchEngineDialog,
    deleteDescription: String,
    message: String?,
    busy: Boolean,
    saving: Boolean,
    onDismiss: () -> Unit,
    onCancelDialog: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    when (dialog) {
        SearchEngineDialog.None -> Unit
        SearchEngineDialog.Discard -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Discard changes?") },
            text = { Text("Your changes have not been saved.") },
            dismissButton = { AppOutlinedButton(onClick = onCancelDialog) { Text("Keep editing") } },
            confirmButton = { AppOutlinedButton(onClick = onConfirmDiscard) { Text("Discard") } },
        )
        is SearchEngineDialog.Delete -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Delete ${dialog.engineName}?") },
            text = {
                Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(deleteDescription)
                        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                    LoadingLayer(saving, Modifier.fillMaxWidth().align(Alignment.TopCenter))
                }
            },
            dismissButton = {
                AppOutlinedButton(onClick = onCancelDialog, enabled = !busy) { Text("Cancel") }
            },
            confirmButton = {
                AppOutlinedButton(onClick = onConfirmDelete, enabled = !busy) { Text("Delete") }
            },
        )
    }
}
