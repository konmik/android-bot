package com.zoffl.mybot.ui.settings.defaultmodel

import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.SettingsDestination

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.ui.settings.components.SettingsSearchField
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.ui.components.ContentReloadProgress

@Composable
fun DefaultModelScreen(
    model: DefaultModelViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val search = state.search
    val enabled = !state.saving
    LifecycleResumeEffect(model) {
        model.resume()
        onPauseOrDispose { }
    }
    val catalog = state.catalog
    SettingsPage(SettingsDestination.DefaultModel(), loading = state.loading && catalog == null) {
        if (catalog == null) {
            state.error?.let { Text(it); TextButton(onClick = model::resume) { Text("Retry") } }
            return@SettingsPage
        }
        val error = state.error ?: catalog.selectionError
        val loadingModels = state.loading || catalog.refreshing
        val canSelect = enabled && !loadingModels
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsSearchField(search, model::editSearch, "Search models", enabled)
            Column {
                Text("Only showing models from configured providers.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Only models supporting images can be selected.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (catalog.hasScopes) Row {
                TextButton(onClick = { model.query("all") }, enabled = enabled) {
                    RadioButton(selected = catalog.scope == "all", onClick = null)
                    Text("All models")
                }
                TextButton(onClick = { model.query("scoped") }, enabled = enabled) {
                    RadioButton(selected = catalog.scope == "scoped", onClick = null)
                    Text("Scoped models")
                }
            }
            catalog.refreshError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            catalog.diagnostics.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            error?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = model::resume, enabled = enabled) { Text("Retry") }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(Modifier.fillMaxSize().selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(catalog.models, key = { "${it.provider}/${it.modelId}" }) { choice ->
                        val selected = choice.ref == catalog.defaultModel
                        Column {
                            Surface(selected = selected, onClick = { model.select(choice.ref) }, enabled = canSelect,
                                modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
                                shape = RoundedCornerShape(16.dp),
                                color = if (selected) lerp(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.colorScheme.secondaryContainer, 0.48f) else Color.Transparent) {
                                Row(Modifier.heightIn(min = 80.dp).padding(horizontal = 16.dp, vertical = 14.dp),
                                    horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = selected, onClick = null)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(choice.name, style = MaterialTheme.typography.bodyLarge)
                                        Text("${choice.provider} / ${choice.modelId}", style = MaterialTheme.typography.bodySmall,
                                            color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            catalog.modelEffort?.takeIf { selected && it.model == choice.ref }?.let { effort ->
                                EffortSelector(effort, model::selectEffort, canSelect)
                            }
                        }
                    }
                    if (catalog.models.isEmpty()) item {
                        Text("No models found.", modifier = Modifier.padding(vertical = 16.dp), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                ContentReloadProgress(loadingModels)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EffortSelector(effort: ModelEffort, onSelect: (String) -> Unit, enabled: Boolean) {
    var expanded by remember(effort.model) { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded && enabled, onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        OutlinedTextField(
            value = effort.level.replaceFirstChar { it.uppercase() },
            onValueChange = {},
            readOnly = true,
            label = { Text("Effort") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded && enabled) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled),
        )
        ExposedDropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            effort.supportedLevels.forEach { level ->
                DropdownMenuItem(text = { Text(level.replaceFirstChar { it.uppercase() }) }, onClick = {
                    expanded = false
                    onSelect(level)
                })
            }
        }
    }
}
