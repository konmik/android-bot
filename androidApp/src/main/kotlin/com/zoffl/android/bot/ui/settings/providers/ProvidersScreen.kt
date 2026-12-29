package com.zoffl.android.bot.ui.settings.providers

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ProvidersScreen(
    onDefaultModel: () -> Unit,
    onNavigate: (ProviderRoute) -> Unit,
    model: ProvidersViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val scope = rememberCoroutineScope()
    var savingEffort by remember { mutableStateOf(false) }

    SettingsPage(SettingsDestination.Providers(), loading = state is ProvidersUiState.Loading) {
        when (val current = state) {
            ProvidersUiState.Loading -> Unit
            is ProvidersUiState.Failed -> Text(current.error.asString())
            is ProvidersUiState.Loaded -> ProvidersLoadedContent(
                loaded = current,
                savingEffort = savingEffort,
                onDefaultModel = onDefaultModel,
                onNavigate = onNavigate,
                onSelectEffort = { targetModel, level ->
                    if (savingEffort) return@ProvidersLoadedContent
                    savingEffort = true
                    scope.launch {
                        try {
                            model.selectEffort(targetModel, level)
                        } finally {
                            savingEffort = false
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun ProvidersLoadedContent(
    loaded: ProvidersUiState.Loaded,
    savingEffort: Boolean,
    onDefaultModel: () -> Unit,
    onNavigate: (ProviderRoute) -> Unit,
    onSelectEffort: (ModelRef, String) -> Unit,
) {
    val enabled = !loaded.refreshing
    DefaultModelSection(
        section = loaded.defaultModel,
        enabled = enabled,
        savingEffort = savingEffort,
        onDefaultModel = onDefaultModel,
        onSelectEffort = onSelectEffort,
    )
    SettingsCategory(
        stringResource(R.string.providers_category_providers),
        loading = loaded.refreshing,
        loadingLabel = stringResource(R.string.providers_refreshing),
    ) {
        if (loaded.configuredProviders.isEmpty() && !loaded.refreshing) {
            SettingsRow(stringResource(R.string.providers_none_configured))
        }
        loaded.configuredProviders.forEach { provider ->
            SettingsRow(
                provider.name,
                provider.status.orEmpty(),
                enabled = enabled && provider.configurable,
            ) {
                onNavigate(provider.destination)
            }
        }
        SettingsRow(
            stringResource(R.string.providers_add),
            stringResource(R.string.providers_add_summary),
            enabled = enabled,
        ) {
            onNavigate(ProviderRoute.Selection)
        }
    }
    loaded.selectionError?.let {
        Text(
            it,
            modifier = Modifier.padding(horizontal = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun DefaultModelSection(
    section: DefaultModelSectionUi,
    enabled: Boolean,
    savingEffort: Boolean,
    onDefaultModel: () -> Unit,
    onSelectEffort: (ModelRef, String) -> Unit,
) {
    Column {
        SettingsCategory(stringResource(R.string.settings_default_model_title)) {
            SettingsRow(
                section.modelName.asString(),
                section.providerName.orEmpty(),
                enabled = enabled,
                onClick = onDefaultModel,
            )
            section.effort?.let { effort ->
                EffortSelector(
                    effort = effort,
                    enabled = enabled && !savingEffort,
                    onSelect = { level -> onSelectEffort(effort.model, level) },
                )
            }
        }
        section.effort?.error?.let { error ->
            Text(
                error,
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun EffortSelector(
    effort: ModelEffortUi,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    var showDialog by remember(effort.model, enabled) { mutableStateOf(false) }
    val effortTitle = stringResource(R.string.providers_effort)
    SettingsRow(effortTitle, effort.selectedLabel, enabled = enabled) { showDialog = true }
    if (showDialog && enabled) AlertDialog(
        onDismissRequest = { showDialog = false },
        title = { Text(effortTitle) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()) {
                effort.options.forEach { option ->
                    val selected = option.level == effort.selectedLevel
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .selectable(selected, role = Role.RadioButton, onClick = {
                                showDialog = false
                                onSelect(option.level)
                            }),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Text(
                            option.label,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        dismissButton = { AppOutlinedButton(onClick = { showDialog = false }) { Text(stringResource(R.string.common_cancel)) } },
        confirmButton = {},
    )
}
