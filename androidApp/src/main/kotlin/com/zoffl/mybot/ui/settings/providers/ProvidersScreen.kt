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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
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
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.settings.ProviderRoute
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
    val loaded = state as? ProvidersUiState.Loaded
    var effortSaving by remember { mutableStateOf(false) }
    var effortError by remember(loaded?.effort?.model) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val refreshing = loaded?.refreshing == true
    val enabled = !refreshing

    SettingsPage(SettingsDestination.Providers(), loading = state is ProvidersUiState.Loading) {
        when (val current = state) {
            ProvidersUiState.Loading -> Text("Preparing provider settings...")
            is ProvidersUiState.Failed -> Text(current.error)
            is ProvidersUiState.Loaded -> {
                Box(Modifier.fillMaxWidth()) {
                    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        Column {
                            SettingsCategory("Default model") {
                                SettingsRow(
                                    current.defaultModelName,
                                    current.defaultProviderName,
                                    enabled = enabled,
                                    onClick = onDefaultModel,
                                )
                                current.effort?.let { effort ->
                                    EffortSelector(effort, enabled = enabled && !effortSaving) { level ->
                                        if (effortSaving || level == effort.level) return@EffortSelector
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
                            if (current.configuredProviders.isEmpty()) SettingsRow("No configured providers")
                            current.configuredProviders.forEach { provider ->
                                SettingsRow(provider.name, provider.status, enabled = provider.enabled) {
                                    onNavigate(provider.destination)
                                }
                            }
                            SettingsRow("Add provider", "Use an account or API key", enabled = enabled) {
                                onNavigate(ProviderRoute.Selection)
                            }
                        }
                    }
                    ContentReloadProgress(refreshing)
                }
                current.selectionError?.let {
                    Text(
                        it,
                        modifier = Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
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
        dismissButton = { AppOutlinedButton(onClick = { showDialog = false }) { Text("Cancel") } },
        confirmButton = {},
    )
}
