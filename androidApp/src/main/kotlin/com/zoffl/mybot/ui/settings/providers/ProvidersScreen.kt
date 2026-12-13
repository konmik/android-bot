package com.zoffl.mybot.ui.settings.providers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ProvidersScreen(
    onDefaultModel: () -> Unit,
    onNavigate: (ProviderRoute) -> Unit,
    model: ProvidersViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var effortSaving by remember { mutableStateOf(false) }
    var effortError by remember(state.effort?.model) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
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
                    SettingsCategory("Default model") {
                        val selected = catalog.defaultModel
                        SettingsRow(
                            selected?.let(modelName) ?: "No default model",
                            selected?.let(providerName).orEmpty(),
                            enabled = enabled,
                            onClick = onDefaultModel,
                        )
                        state.effort?.let { effort ->
                            EffortSelector(effort, enabled = enabled && !effortSaving) { level ->
                                if (effortSaving) return@EffortSelector
                                effortSaving = true
                                effortError = null
                                scope.launch {
                                    try {
                                        model.selectEffort(effort.model, level).handleFailure { effortError = it }
                                    } finally {
                                        effortSaving = false
                                    }
                                }
                            }
                        }
                    }
                    effortError?.let {
                        Text(
                            it,
                            modifier = Modifier.padding(horizontal = 16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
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
            Text(
                it,
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun EffortSelector(effort: ModelEffort, enabled: Boolean, onSelect: (String) -> Unit) {
    var showDialog by remember(effort.model, enabled) { mutableStateOf(false) }
    SettingsRow("Effort", effort.level.replaceFirstChar { it.uppercase() }, enabled = enabled) { showDialog = true }
    if (showDialog && enabled) AlertDialog(
        onDismissRequest = { showDialog = false },
        title = { Text("Effort") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()) {
                effort.supportedLevels.forEach { level ->
                    val selected = level == effort.level
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .selectable(selected, role = Role.RadioButton, onClick = {
                                showDialog = false
                                onSelect(level)
                            }),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Text(
                            level.replaceFirstChar { it.uppercase() },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = { showDialog = false }) { Text("Cancel") } },
        confirmButton = {},
    )
}
