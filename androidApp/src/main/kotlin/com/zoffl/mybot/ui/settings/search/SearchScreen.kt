package com.zoffl.mybot.ui.settings.search

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsCategory
import com.zoffl.mybot.ui.settings.components.SettingsRow

@Composable
fun SearchScreen(onAdd: () -> Unit, onEdit: (SettingsDestination.SearchEditor) -> Unit,
    model: SearchViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    val preferences = state as? SearchScreenState.Loaded
    val loading = state == SearchScreenState.Loading
    val message = (state as? SearchScreenState.Unavailable)?.message
    val engineIcon = ImageVector.vectorResource(R.drawable.ic_search_engine)
    SettingsPage(SettingsDestination.Search()) {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            item { Text("Manage your engines and choose a default for web searches.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (message != null) item { Text(message, color = MaterialTheme.colorScheme.error) }
            if (showSearchEnginesCard(preferences, loading)) item {
                SearchEnginesCard(preferences, loading, engineIcon, onAdd, onEdit)
            }
            if (hasConfiguredSearchEngines(preferences)) item {
                SearchDefaultEngineNote(preferences)
            }
        }
    }
}

private fun showSearchEnginesCard(preferences: SearchScreenState.Loaded?, loading: Boolean): Boolean =
    if (preferences != null) true else loading

private fun hasConfiguredSearchEngines(preferences: SearchScreenState.Loaded?): Boolean =
    if (preferences != null) preferences.engines.isNotEmpty() else false

@Composable
private fun SearchEnginesCard(
    preferences: SearchScreenState.Loaded?,
    loading: Boolean,
    engineIcon: ImageVector,
    onAdd: () -> Unit,
    onEdit: (SettingsDestination.SearchEditor) -> Unit,
) {
    Box(Modifier.fillMaxWidth()) {
        if (preferences != null) SettingsCategory("Your engines") {
            if (preferences.engines.isEmpty()) SettingsRow("No engines added yet")
            preferences.engines.forEach { engine ->
                SettingsRow(engine.name, engine.description, icon = engineIcon, onClick = { onEdit(SettingsDestination.SearchEditor(engine.id, adding = false)) })
            }
            SettingsRow("Add search engine", icon = Icons.Outlined.Add, onClick = onAdd)
        }
        ContentReloadProgress(loading)
    }
}

@Composable
private fun SearchDefaultEngineNote(preferences: SearchScreenState.Loaded?) {
    if (preferences == null) return
    val text = if (preferences.defaultEngine == null) "Select a default engine to use web search."
        else "Only the default engine is used for web searches."
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}
