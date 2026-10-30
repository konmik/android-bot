package com.zoffl.mybot.ui.settings.search

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow
import org.koin.compose.koinInject

@Composable
fun SearchScreen(onAdd: () -> Unit, onEdit: (SettingsDestination.SearchEditor) -> Unit,
    settings: WebSearch = koinInject(), service: AppStateService = koinInject(),
    model: SearchViewModel = koinViewModel(parameters = { parametersOf(settings, service) })) {
    val state by model.state.collectAsState()
    val preferences = state.preferences
    val engineIcon = ImageVector.vectorResource(R.drawable.ic_search_engine)
    SettingsPage(SettingsDestination.Search(), loading = state.busy) {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            item { Text("Manage your engines and choose a default for web searches.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            state.message?.let { message -> item {
                Text(message, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = model::reload) { Text("Retry") }
            } }
            if (preferences.loaded) item {
                SettingsCategory("Your engines") {
                    if (preferences.engines.isEmpty()) SettingsRow("No engines added yet")
                    preferences.engines.forEach { id ->
                        val engine = preferences.catalogue.firstOrNull { it.id == id }
                        val summary = when {
                            preferences.defaultEngine == id -> "Default search engine"
                            id in preferences.configuredKeys -> "API key saved"
                            engine?.requiresKey == true -> "API key required"
                            engine?.hasApiKey == true -> "API key optional"
                            engine == null -> "Saved engine"
                            else -> "No API key needed"
                        }
                        SettingsRow(preferences.displayNames.getValue(id), summary, icon = engineIcon, onClick = { onEdit(SettingsDestination.SearchEditor(id, adding = false)) })
                    }
                    SettingsRow("Add search engine", icon = Icons.Default.Add, onClick = onAdd)
                }
            }
            if (preferences.loaded && preferences.engines.isNotEmpty()) item {
                Text(if (preferences.defaultEngine == null) "Select a default engine to use web search." else "Only the default engine is used for web searches.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
