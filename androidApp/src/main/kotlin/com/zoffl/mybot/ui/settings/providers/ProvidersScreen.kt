package com.zoffl.mybot.ui.settings.providers

import com.zoffl.mybot.ui.settings.SettingsDestination

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.ProviderRoute

@Composable
fun ProvidersScreen(
    onDefaultModel: () -> Unit,
    onNavigate: (ProviderRoute) -> Unit,
    model: ProvidersViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val catalog = state.catalog
    val refreshing = catalog?.refreshing == true
    val enabled = !refreshing
    SettingsPage(SettingsDestination.Providers()) {
        if (catalog == null) {
            if (state.loading) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Preparing provider settings...")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
            state.loadError?.let { Text(it) }
            return@SettingsPage
        }
        val modelName: (ModelRef) -> String = { ref -> catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId }
        val providerName: (ModelRef) -> String = { ref -> catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider }
        Box(Modifier.fillMaxWidth()) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Column {
                    Column(Modifier.clickable(enabled = enabled, onClick = onDefaultModel)) {
                        SettingsCategory("Default model") {
                            val selected = catalog.defaultModel
                            SettingsRow(selected?.let(modelName) ?: "No default model", selected?.let(providerName).orEmpty())
                        }
                    }
                    state.effort?.let { effort ->
                        EffortSelector(effort, enabled = enabled && !state.effortSaving) { level -> model.selectEffort(effort.model, level) }
                    }
                    state.effortError?.let {
                        Text(it, modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error)
                    }
                }
                SettingsCategory("Providers") {
                    val configured = catalog.providers.filter { it.configured }
                    if (configured.isEmpty()) SettingsRow("No configured providers")
                    configured.forEach { provider ->
                        SettingsRow(provider.name, provider.status.orEmpty(), enabled = enabled && provider.methods.isNotEmpty()) {
                            val method = provider.methods.singleOrNull()
                            onNavigate(when {
                                method == null -> ProviderRoute.ProviderMethods(provider.id)
                                method.interactive -> ProviderRoute.Authentication(provider.id, method.id)
                                else -> ProviderRoute.Setup(provider.id, method.id)
                            })
                        }
                    }
                    SettingsRow("Add provider", "Use an account or API key", enabled = enabled) { onNavigate(ProviderRoute.Selection) }
                }
            }
            ContentReloadProgress(refreshing)
        }
        catalog.selectionError?.let {
            Text(it, modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EffortSelector(effort: ModelEffort, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember(effort.model) { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded && enabled, onExpandedChange = { expanded = it },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        OutlinedTextField(
            value = effort.level.replaceFirstChar { it.uppercase() },
            onValueChange = {},
            enabled = enabled,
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
