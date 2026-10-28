package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.ui.settings.components.SettingsSearchField

internal fun interface ModelQuery {
    operator fun invoke(search: String, scope: String?)
}

@Composable
internal fun DefaultModelScreen(
    onSelect: (ModelRef) -> Unit,
    onQuery: ModelQuery,
    onAddProvider: () -> Unit,
    onRetry: () -> Unit,
    service: AppStateService = koinInject(),
    model: DefaultModelViewModel = viewModel { DefaultModelViewModel(service) },
) {
    val appState by model.appState.collectAsState()
    val state by model.state.collectAsState()
    val search = state.search
    val catalog = appState.settingsCatalog ?: return
    val enabled = appState.settings.enabled
    val error = appState.providerFailure ?: appState.settings.providerError ?: catalog.selectionError
    androidx.compose.runtime.DisposableEffect(model) { onDispose { model.reset() } }
    LaunchedEffect(search) { model.query(catalog.scope, onQuery) }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsSearchField(search, model::editSearch, "Search models", enabled)
        Column {
            Text("Only showing models from configured providers.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Only models supporting images can be selected.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = onAddProvider, enabled = enabled) { Text("Add provider") }
        }
        if (catalog.hasScopes) Row {
            TextButton(onClick = { model.query("all", onQuery) }, enabled = enabled) {
                RadioButton(selected = catalog.scope == "all", onClick = null)
                Text("All models")
            }
            TextButton(onClick = { model.query("scoped", onQuery) }, enabled = enabled) {
                RadioButton(selected = catalog.scope == "scoped", onClick = null)
                Text("Scoped models")
            }
        }
        if (catalog.refreshing) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text("Refreshing model catalogs...", style = MaterialTheme.typography.bodySmall)
        }
        catalog.refreshError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        catalog.diagnostics.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        error?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry, enabled = enabled) { Text("Retry") }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(catalog.models, key = { "${it.provider}/${it.modelId}" }) { model ->
                val selected = model.ref == catalog.defaultModel
                Surface(selected = selected, onClick = { onSelect(model.ref) }, enabled = enabled,
                    modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
                    shape = RoundedCornerShape(16.dp),
                    color = if (selected) lerp(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.colorScheme.secondaryContainer, 0.48f) else Color.Transparent) {
                    Row(Modifier.heightIn(min = 80.dp).padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected, onClick = null)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(model.name, style = MaterialTheme.typography.bodyLarge)
                            Text("${model.provider} / ${model.modelId}", style = MaterialTheme.typography.bodySmall,
                                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if (catalog.models.isEmpty()) item {
                Text("No models found.", modifier = Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
