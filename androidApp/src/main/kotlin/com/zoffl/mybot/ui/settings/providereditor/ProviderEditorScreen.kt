package com.zoffl.mybot.ui.settings.providereditor

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.viewModelArguments
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderEditorScreen(destination: ProviderRoute.Editor, onBack: () -> Unit,
    onAuthenticate: (ProviderRoute.Authentication) -> Unit, onSaved: () -> Unit,
    model: ProviderEditorViewModel = koinViewModel(extras = viewModelArguments {
        putString("provider", destination.provider); putString("method", destination.method)
    })) {
    val state by model.state.collectAsState()
    BackHandler(enabled = state.leaving || state.hasChanges) { model.requestBack(onBack) }
    LaunchedEffect(state.phase) {
        if (state.phase == ProviderEditorPhase.Completed) onSaved()
    }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(title = { Text("Add provider", fontSize = 22.sp) },
                navigationIcon = { IconButton(onClick = { model.requestBack(onBack) }, enabled = !state.leaving) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background))
        },
        bottomBar = {
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = { model.requestBack(onBack) }, enabled = !state.leaving,
                    modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel") }
                Button(onClick = model::save, enabled = state.canSave,
                    modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Save") }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp)) {
                state.provider?.let { Text(it.name, style = MaterialTheme.typography.headlineMedium) }
                state.method?.let {
                    if (it.interactive) {
                        OutlinedButton(onClick = {
                            model.connect { draftId ->
                                onAuthenticate(ProviderRoute.Authentication(destination.provider, destination.method, draftId))
                            }
                        }, enabled = state.canConnect) { Text("Connect") }
                    } else {
                        Text(it.name, style = MaterialTheme.typography.bodyLarge)
                    }
                    val status = if (state.draftConnected) "Connected" else it.status
                    if (status.isNotBlank()) Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Surface(modifier = Modifier.toggleable(value = state.useAsDefault, enabled = state.selectable,
                        role = Role.Switch, onValueChange = model::selectDefault), shape = RoundedCornerShape(24.dp)) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("Select as default provider", Modifier.weight(1f))
                            Switch(checked = state.useAsDefault, onCheckedChange = null, enabled = state.selectable)
                        }
                    }
                    Text(when {
                        state.currentDefault -> "This is your default provider. Select another provider to replace it."
                        state.firstProvider -> "Your first provider will be selected as the default."
                        else -> "When selected, a model from this provider will be used by default."
                    }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.method == null && !state.busy) TextButton(onClick = model::reload) { Text("Retry") }
            }
            val loading = state.phase == ProviderEditorPhase.Loading
            LoadingLayer(state.leaving || (loading && state.provider == null), Modifier.matchParentSize())
            ContentReloadProgress(loading && state.provider != null, Modifier.padding(horizontal = 24.dp))
        }
    }
    if (state.discard) AlertDialog(onDismissRequest = model::dismissDiscard,
        title = { Text("Discard changes?") }, text = { Text("Your changes have not been saved.") },
        dismissButton = { TextButton(onClick = model::dismissDiscard) { Text("Keep editing") } },
        confirmButton = { TextButton(onClick = { model.discard(onBack) }) { Text("Discard") } })
}
