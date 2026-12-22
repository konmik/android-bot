package com.zoffl.mybot.ui.settings.searchengine

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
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
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingButtonContent
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private sealed interface SearchEngineDialog {
    data object None : SearchEngineDialog
    data object Discard : SearchEngineDialog
    data class Delete(val engineName: String) : SearchEngineDialog
}

private enum class SearchEngineAction { Saving, Deleting }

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
    var activeAction by remember { mutableStateOf<SearchEngineAction?>(null) }
    var actionError by remember { mutableStateOf<UiText?>(null) }
    var dialog by remember { mutableStateOf<SearchEngineDialog>(SearchEngineDialog.None) }
    val mutating = activeAction != null
    val scope = rememberCoroutineScope()
    val form = resolveSearchEngineForm(state, editedApiKey, editedDefault, mutating, actionError)
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher

    fun resetEditor() {
        editedApiKey = null
        editedDefault = null
        keyVisible = false
        dialog = SearchEngineDialog.None
    }

    fun applyFailure(error: UiText) {
        if (error != UiText.Literal("")) actionError = error
    }

    fun handleBack() {
        if (mutating) return
        if (form.hasChanges) {
            dialog = SearchEngineDialog.Discard
        } else {
            resetEditor()
            onBack()
        }
    }

    fun runMutation(action: SearchEngineAction, operation: suspend () -> Result<Unit, UiText>) {
        activeAction = action
        actionError = null
        scope.launch {
            try {
                when (val result = operation()) {
                    is Result.Success -> {
                        resetEditor()
                        onSaved()
                    }
                    is Result.Failure -> applyFailure(result.error)
                }
            } finally {
                activeAction = null
            }
        }
    }

    fun runSave() {
        if (form.busy || form.loaded == null) return
        runMutation(SearchEngineAction.Saving) { model.save(form.apiKey, form.useAsDefault) }
    }

    fun runDelete() {
        if (form.busy || state.adding) return
        runMutation(SearchEngineAction.Deleting) { model.delete() }
    }

    BackHandler(enabled = mutating || form.hasChanges) { handleBack() }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
                title = {
                    Text(
                        stringResource(if (state.adding) R.string.settings_add_search_engine_title else R.string.settings_edit_search_engine_title),
                        fontSize = 22.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    AppIconButton(onClick = { dispatcher.onBackPressed() }, enabled = !mutating) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TopBarLoadingSlot(form.loading)
                },
            )
        },
        bottomBar = {
            SearchEngineBottomBar(
                adding = state.adding,
                loaded = form.loaded,
                busy = form.busy,
                mutating = mutating,
                saving = activeAction == SearchEngineAction.Saving,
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
            onApiKeyChange = { value ->
                if (!form.busy) {
                    editedApiKey = value
                    actionError = null
                }
            },
            onToggleKeyVisibility = { if (!mutating) keyVisible = toggleKeyVisibility(keyVisible) },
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
        deleting = activeAction == SearchEngineAction.Deleting,
        onDismiss = { if (!mutating) dialog = SearchEngineDialog.None },
        onCancelDialog = { dialog = SearchEngineDialog.None },
        onConfirmDiscard = {
            resetEditor()
            onBack()
        },
        onConfirmDelete = ::runDelete,
    )
}

@Composable
private fun SearchEngineDialogHost(
    dialog: SearchEngineDialog,
    deleteDescription: UiText?,
    message: UiText?,
    busy: Boolean,
    deleting: Boolean,
    onDismiss: () -> Unit,
    onCancelDialog: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onConfirmDelete: () -> Unit,
) {
    when (dialog) {
        SearchEngineDialog.None -> Unit
        SearchEngineDialog.Discard -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.common_discard_changes_title)) },
            text = { Text(stringResource(R.string.common_discard_changes_message)) },
            dismissButton = { AppOutlinedButton(onClick = onCancelDialog) { Text(stringResource(R.string.common_keep_editing)) } },
            confirmButton = { AppOutlinedButton(onClick = onConfirmDiscard) { Text(stringResource(R.string.common_discard)) } },
        )
        is SearchEngineDialog.Delete -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.search_engine_delete_title, dialog.engineName)) },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(deleteDescription?.asString().orEmpty())
                    message?.let { Text(it.asString(), modifier = Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = {
                AppOutlinedButton(onClick = onCancelDialog, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
            },
            confirmButton = {
                AppOutlinedButton(onClick = onConfirmDelete, enabled = !busy) {
                    LoadingButtonContent(deleting) { Text(stringResource(R.string.common_delete)) }
                }
            },
        )
    }
}
