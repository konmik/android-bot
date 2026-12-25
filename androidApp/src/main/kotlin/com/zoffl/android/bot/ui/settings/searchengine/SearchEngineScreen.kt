package com.zoffl.android.bot.ui.settings.searchengine

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.LoadingButtonContent
import com.zoffl.android.bot.ui.components.TopBarLoadingSlot
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.viewModelArguments
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private enum class SearchEngineDialog { None, Discard, Delete }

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
    val scope = rememberCoroutineScope()
    var editedApiKey by rememberSaveable(destination.engineId, destination.adding) { mutableStateOf<String?>(null) }
    var editedDefault by rememberSaveable(destination.engineId, destination.adding) { mutableStateOf<Boolean?>(null) }
    var keyVisible by remember(destination.engineId, destination.adding) { mutableStateOf(false) }
    var dialog by rememberSaveable(destination.engineId, destination.adding) { mutableStateOf(SearchEngineDialog.None) }
    var saving by remember(destination.engineId, destination.adding) { mutableStateOf(false) }
    var deleting by remember(destination.engineId, destination.adding) { mutableStateOf(false) }
    var saveError by remember(destination.engineId, destination.adding) { mutableStateOf<UiText?>(null) }
    var deleteError by remember(destination.engineId, destination.adding) { mutableStateOf<UiText?>(null) }

    val loaded = state as? SearchEngineUiState.Loaded
    val loading = state is SearchEngineUiState.Loading
    val mutating = saving || deleting
    val busy = loading || mutating
    val hasChanges = hasUnsavedSearchChanges(loaded, editedApiKey, editedDefault)

    fun resetEditor() {
        editedApiKey = null
        editedDefault = null
        keyVisible = false
        dialog = SearchEngineDialog.None
        saveError = null
        deleteError = null
    }

    fun requestBack() {
        if (mutating) return
        if (hasChanges) {
            dialog = SearchEngineDialog.Discard
        } else {
            resetEditor()
            onBack()
        }
    }

    BackHandler(enabled = shouldInterceptSearchBack(mutating, hasChanges)) {
        if (!mutating) dialog = SearchEngineDialog.Discard
    }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            SearchEngineTopBar(
                adding = destination.adding,
                loading = loading,
                backEnabled = !mutating,
                onBack = ::requestBack,
            )
        },
        bottomBar = {
            SearchEngineBottomBar(
                loaded = loaded,
                busy = busy,
                mutating = mutating,
                saving = saving,
                onRequestDelete = {
                    if (!busy) {
                        deleteError = null
                        dialog = SearchEngineDialog.Delete
                    }
                },
                onCancel = ::requestBack,
                onSave = {
                    val current = loaded ?: return@SearchEngineBottomBar
                    if (busy) return@SearchEngineBottomBar
                    val apiKey = editedApiKey ?: current.savedKey
                    val useAsDefault = resolveUseAsDefault(current.defaultState, editedDefault)
                    saving = true
                    saveError = null
                    scope.launch {
                        try {
                            when (val result = model.save(apiKey, useAsDefault)) {
                                is Result.Success -> {
                                    resetEditor()
                                    onSaved()
                                }
                                is Result.Failure -> saveError = result.error
                            }
                        } finally {
                            saving = false
                        }
                    }
                },
            )
        },
    ) { insets ->
        SearchEngineScreenBody(
            insets = insets,
            state = state,
            editedApiKey = editedApiKey,
            editedDefault = editedDefault,
            saveError = saveError,
            busy = busy,
            keyVisible = keyVisible,
            onApiKeyChange = { value ->
                if (!busy) {
                    editedApiKey = value
                    saveError = null
                }
            },
            onToggleKeyVisibility = { keyVisible = toggleVisibility(keyVisible, mutating) },
            onToggleDefault = { value ->
                editedDefault = value
                saveError = null
            },
        )
    }
    SearchEngineModals(
        dialog = dialog,
        loaded = loaded,
        adding = destination.adding,
        busy = busy,
        mutating = mutating,
        deleting = deleting,
        deleteError = deleteError,
        onDismiss = {
            if (!mutating) {
                deleteError = null
                dialog = SearchEngineDialog.None
            }
        },
        onConfirmDiscard = {
            resetEditor()
            onBack()
        },
        onConfirmDelete = {
            if (busy || destination.adding) return@SearchEngineModals
            deleting = true
            deleteError = null
            scope.launch {
                try {
                    when (val result = model.delete()) {
                        is Result.Success -> {
                            resetEditor()
                            onSaved()
                        }
                        is Result.Failure -> deleteError = result.error
                    }
                } finally {
                    deleting = false
                }
            }
        },
    )
}

private fun shouldInterceptSearchBack(mutating: Boolean, hasChanges: Boolean): Boolean =
    mutating || hasChanges

fun toggleVisibility(current: Boolean, mutating: Boolean): Boolean =
    if (mutating) current else !current

private fun hasUnsavedSearchChanges(
    loaded: SearchEngineUiState.Loaded?,
    editedApiKey: String?,
    editedDefault: Boolean?,
): Boolean = loaded != null && hasSearchEngineChanges(loaded, editedApiKey ?: loaded.savedKey, editedDefault)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchEngineTopBar(
    adding: Boolean,
    loading: Boolean,
    backEnabled: Boolean,
    onBack: () -> Unit,
) {
    TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            scrolledContainerColor = MaterialTheme.colorScheme.background,
        ),
        title = {
            Text(
                stringResource(if (adding) R.string.settings_add_search_engine_title else R.string.settings_edit_search_engine_title),
                fontSize = 22.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            AppIconButton(onClick = onBack, enabled = backEnabled) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.common_back))
            }
        },
        actions = {
            TopBarLoadingSlot(loading)
        },
    )
}

@Composable
private fun SearchEngineModals(
    dialog: SearchEngineDialog,
    loaded: SearchEngineUiState.Loaded?,
    adding: Boolean,
    busy: Boolean,
    mutating: Boolean,
    deleting: Boolean,
    deleteError: UiText?,
    onDismiss: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    when (dialog) {
        SearchEngineDialog.None -> Unit
        SearchEngineDialog.Discard -> DiscardSearchEngineChangesModal(
            onDismiss = onDismiss,
            onConfirm = onConfirmDiscard,
        )
        SearchEngineDialog.Delete -> DeleteSearchEngineModalIfReady(
            loaded = loaded,
            adding = adding,
            mutating = mutating,
            busy = busy,
            deleting = deleting,
            deleteError = deleteError,
            onDismiss = onDismiss,
            onConfirm = onConfirmDelete,
        )
    }
}

@Composable
private fun DeleteSearchEngineModalIfReady(
    loaded: SearchEngineUiState.Loaded?,
    adding: Boolean,
    mutating: Boolean,
    busy: Boolean,
    deleting: Boolean,
    deleteError: UiText?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (!canDisplayDeleteModal(loaded, adding, mutating)) return
    val current = loaded ?: return
    DeleteSearchEngineModal(
        engineName = current.engine.displayName,
        deleteDescription = current.deleteDescription,
        deleteError = deleteError,
        busy = busy,
        deleting = deleting,
        onDismiss = onDismiss,
        onConfirm = onConfirm,
    )
}

fun canDisplayDeleteModal(loaded: SearchEngineUiState.Loaded?, adding: Boolean, mutating: Boolean): Boolean =
    loaded != null && (!adding || mutating)

@Composable
private fun DiscardSearchEngineChangesModal(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.common_discard_changes_title)) },
        text = { Text(stringResource(R.string.common_discard_changes_message)) },
        dismissButton = { AppOutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.common_keep_editing)) } },
        confirmButton = { AppOutlinedButton(onClick = onConfirm) { Text(stringResource(R.string.common_discard)) } },
    )
}

@Composable
private fun DeleteSearchEngineModal(
    engineName: String,
    deleteDescription: UiText?,
    deleteError: UiText?,
    busy: Boolean,
    deleting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.search_engine_delete_title, engineName)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(deleteDescription?.asString().orEmpty())
                deleteError?.let { error ->
                    Text(error.asString(), modifier = Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        dismissButton = {
            AppOutlinedButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
        },
        confirmButton = {
            AppOutlinedButton(onClick = onConfirm, enabled = !busy) {
                LoadingButtonContent(deleting) { Text(stringResource(R.string.common_delete)) }
            }
        },
    )
}
