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

    val loaded = state as? SearchEngineUiState.Loaded
    val loading = state is SearchEngineUiState.Loading
    val engine = loaded?.engine
    val savedKey = loaded?.savedKey.orEmpty()
    val savedDefault = loaded?.savedDefault == true
    val apiKey = editedApiKey ?: savedKey
    val useAsDefault = editedDefault ?: savedDefault

    val busy = loading || saving
    val hasChanges = loaded != null && (apiKey != savedKey || useAsDefault != savedDefault)
    val message = actionError ?: (state as? SearchEngineUiState.Failed)?.error
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher

    fun handleBack() {
        if (saving) return
        if (hasChanges) {
            dialog = SearchEngineDialog.Discard
        } else {
            editedApiKey = null
            editedDefault = null
            keyVisible = false
            onBack()
        }
    }

    BackHandler(enabled = saving || hasChanges) { handleBack() }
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
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!state.adding && engine != null) {
                    AppOutlinedButton(
                        onClick = {
                            if (!busy) {
                                actionError = null
                                dialog = SearchEngineDialog.Delete(engine.displayName)
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = RoundedCornerShape(24.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) { Text("Delete engine") }
                }
                Spacer(Modifier.weight(1f))
                AppOutlinedButton(
                    onClick = { dispatcher.onBackPressed() },
                    enabled = !saving,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text("Cancel") }
                Button(
                    onClick = {
                        if (busy || engine == null) return@Button
                        saving = true
                        actionError = null
                        scope.launch {
                            try {
                                when (val result = model.save(apiKey, useAsDefault)) {
                                    is Result.Success -> {
                                        editedApiKey = null
                                        editedDefault = null
                                        keyVisible = false
                                        dialog = SearchEngineDialog.None
                                        onSaved()
                                    }
                                    is Result.Failure -> if (result.error.isNotEmpty()) actionError = result.error
                                }
                            } finally {
                                saving = false
                            }
                        }
                    },
                    enabled = !busy && engine != null,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text("Save") }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                engine?.let { Text(it.displayName, style = MaterialTheme.typography.headlineMedium) }
                if (engine?.hasApiKey == true) {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { if (!busy) { editedApiKey = it; actionError = null } },
                        label = { Text("API key") },
                        supportingText = if (!engine.requiresKey) ({ Text("Optional") }) else null,
                        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        trailingIcon = {
                            AppIconButton(onClick = { if (!saving) keyVisible = !keyVisible }, enabled = !busy) {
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
                } else if (engine != null) {
                    Text("This engine does not support an API key.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (engine?.hasApiKey == false) {
                    Text(
                        "This engine may temporarily limit or block automated searches.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (loaded != null) {
                    val selectable = !busy && loaded.defaultEngine != loaded.engineId && loaded.engineIds.isNotEmpty()
                    Surface(
                        modifier = Modifier.toggleable(
                            value = useAsDefault,
                            enabled = selectable,
                            role = Role.Switch,
                            onValueChange = { value ->
                                if (selectable) {
                                    editedDefault = value
                                    actionError = null
                                }
                            },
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
                        when {
                            loaded.defaultEngine == loaded.engineId -> "This is your default engine. Select another engine to replace it."
                            loaded.engineIds.isEmpty() -> "Your first engine will be selected as the default."
                            else -> "When selected, this engine will be used for web searches."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
            ContentReloadProgress(loading, Modifier.padding(horizontal = 24.dp))
            LoadingLayer(saving && dialog !is SearchEngineDialog.Delete, Modifier.fillMaxWidth().align(Alignment.TopCenter))
        }
    }
    when (val activeDialog = dialog) {
        SearchEngineDialog.None -> Unit
        SearchEngineDialog.Discard -> AlertDialog(
            onDismissRequest = { if (!saving) dialog = SearchEngineDialog.None },
            title = { Text("Discard changes?") },
            text = { Text("Your changes have not been saved.") },
            dismissButton = { AppOutlinedButton(onClick = { dialog = SearchEngineDialog.None }) { Text("Keep editing") } },
            confirmButton = {
                AppOutlinedButton(
                    onClick = {
                        editedApiKey = null
                        editedDefault = null
                        keyVisible = false
                        dialog = SearchEngineDialog.None
                        onBack()
                    },
                ) { Text("Discard") }
            },
        )
        is SearchEngineDialog.Delete -> AlertDialog(
            onDismissRequest = { if (!saving) dialog = SearchEngineDialog.None },
            title = { Text("Delete ${activeDialog.engineName}?") },
            text = {
                Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(loaded?.deleteDescription.orEmpty())
                        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                    LoadingLayer(saving, Modifier.fillMaxWidth().align(Alignment.TopCenter))
                }
            },
            dismissButton = {
                AppOutlinedButton(onClick = { dialog = SearchEngineDialog.None }, enabled = !busy) { Text("Cancel") }
            },
            confirmButton = {
                AppOutlinedButton(
                    onClick = {
                        if (busy || state.adding) return@AppOutlinedButton
                        saving = true
                        actionError = null
                        scope.launch {
                            try {
                                when (val result = model.delete()) {
                                    is Result.Success -> {
                                        editedApiKey = null
                                        editedDefault = null
                                        keyVisible = false
                                        dialog = SearchEngineDialog.None
                                        onSaved()
                                    }
                                    is Result.Failure -> if (result.error.isNotEmpty()) actionError = result.error
                                }
                            } finally {
                                saving = false
                            }
                        }
                    },
                    enabled = !busy,
                ) { Text("Delete") }
            },
        )
    }
}
