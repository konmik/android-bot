package com.zoffl.mybot.ui.settings.searchengine

import com.zoffl.mybot.ui.viewModelArguments
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.components.LoadingLayer

import androidx.compose.foundation.layout.Box

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.settings.SettingsDestination

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchEngineScreen(destination: SettingsDestination.SearchEditor, onBack: () -> Unit, onSaved: () -> Unit,
    model: SearchEngineViewModel = koinViewModel(key = "search-engine:${destination.engineId}:${destination.adding}", extras = viewModelArguments { putString("engine-id", destination.engineId); putBoolean("adding", destination.adding) })) {
    val state by model.state.collectAsState()
    val engine = state.engine
    val loading = state.phase == SearchEnginePhase.Loading
    val dispatcher = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
    LifecycleResumeEffect(state.phase) {
        if (state.phase == SearchEnginePhase.Completed) {
            model.consumeCompletion()
            onSaved()
        }
        onPauseOrDispose { }
    }
    BackHandler(enabled = state.saving || state.hasChanges) { model.requestBack(onBack) }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
                title = { Text(if (state.adding) "Add search engine" else "Edit search engine", fontSize = 22.sp) },
                navigationIcon = { IconButton(onClick = { dispatcher.onBackPressed() }, enabled = !state.saving) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                } })
        },
        bottomBar = {
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!state.adding && engine != null) OutlinedButton(onClick = model::requestDelete, enabled = !state.busy,
                    modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(24.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Text("Delete engine")
                }
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = { dispatcher.onBackPressed() }, enabled = !state.saving,
                    modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(24.dp), contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel") }
                Button(onClick = model::save, enabled = !state.busy && engine != null,
                    modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(24.dp), contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Save") }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)) {
                engine?.let { Text(it.displayName, style = MaterialTheme.typography.headlineMedium) }
                if (engine?.hasApiKey == true) {
                    OutlinedTextField(value = state.apiKey, onValueChange = model::editKey, label = { Text("API key") },
                        supportingText = if (!engine.requiresKey) ({ Text("Optional") }) else null,
                        visualTransformation = if (state.keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        trailingIcon = { IconButton(onClick = model::revealKey, enabled = !state.busy) {
                            Icon(painterResource(R.drawable.ic_search_key_visibility), if (state.keyVisible) "Hide API key" else "Show API key")
                        } },
                        singleLine = true, enabled = !state.busy, modifier = Modifier.fillMaxWidth())
                } else if (engine != null) Text("This engine does not support an API key.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (engine?.hasApiKey == false) {
                    Text("This engine may temporarily limit or block automated searches.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (engine != null) {
                    val selectable = !state.busy && state.defaultEngine != state.engineId && state.engineIds.isNotEmpty()
                    Surface(modifier = Modifier.toggleable(value = state.useAsDefault, enabled = selectable, role = Role.Switch,
                        onValueChange = model::selectDefault), shape = RoundedCornerShape(24.dp)) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Select as default search engine", Modifier.weight(1f))
                            Switch(checked = state.useAsDefault, onCheckedChange = null, enabled = selectable)
                        }
                    }
                    Text(when {
                        state.defaultEngine == state.engineId -> "This is your default engine. Select another engine to replace it."
                        state.engineIds.isEmpty() -> "Your first engine will be selected as the default."
                        else -> "When selected, this engine will be used for web searches."
                    }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (engine == null && !state.busy) TextButton(onClick = model::reload) { Text("Retry") }
            }
            ContentReloadProgress(loading, Modifier.padding(horizontal = 24.dp))
            LoadingLayer(state.busy && !loading && state.dialog !is SearchEngineDialog.Delete, Modifier.matchParentSize())
        }
    }
    when (val dialog = state.dialog) {
        SearchEngineDialog.None -> Unit
        SearchEngineDialog.Discard -> AlertDialog(onDismissRequest = model::dismissDialog,
            title = { Text("Discard changes?") }, text = { Text("Your changes have not been saved.") },
            dismissButton = { TextButton(onClick = model::dismissDialog) { Text("Keep editing") } },
            confirmButton = { TextButton(onClick = { model.discard(onBack) }) { Text("Discard") } })
        is SearchEngineDialog.Delete -> {
            val replacement = state.engineIds.firstOrNull { it != state.engineId }
            val detail = if (state.defaultEngine == state.engineId) {
                if (replacement == null) " You will need to add an engine before searching again."
                else " ${state.engineNames.getValue(replacement)} will become the default search engine."
            } else ""
            AlertDialog(onDismissRequest = model::dismissDialog, title = { Text("Delete ${dialog.engineName}?") },
                text = { Box(Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("This removes the engine and its saved API key.$detail")
                        state.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                    LoadingLayer(state.saving, Modifier.matchParentSize(), backgroundColor = MaterialTheme.colorScheme.surfaceContainerHigh)
                } }, dismissButton = { TextButton(onClick = model::dismissDialog, enabled = !state.busy) { Text("Cancel") } },
                confirmButton = { TextButton(onClick = model::delete, enabled = !state.busy) { Text("Delete") } })
        }
    }
}
