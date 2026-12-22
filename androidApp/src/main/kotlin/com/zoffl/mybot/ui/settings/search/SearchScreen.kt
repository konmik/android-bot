package com.zoffl.mybot.ui.settings.search

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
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
    SettingsPage(SettingsDestination.Search(), loading = loading) {
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            item { Text(stringResource(R.string.search_intro), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (message != null) item { Text(message, color = MaterialTheme.colorScheme.error) }
            if (preferences != null) item {
                SearchEnginesCard(preferences, engineIcon, onAdd, onEdit)
            }
            if (hasConfiguredSearchEngines(preferences)) item {
                SearchDefaultEngineNote(preferences)
            }
        }
    }
}

private fun hasConfiguredSearchEngines(preferences: SearchScreenState.Loaded?): Boolean =
    if (preferences != null) preferences.engines.isNotEmpty() else false

@Composable
private fun SearchEnginesCard(
    preferences: SearchScreenState.Loaded,
    engineIcon: ImageVector,
    onAdd: () -> Unit,
    onEdit: (SettingsDestination.SearchEditor) -> Unit,
) {
    SettingsCategory(stringResource(R.string.search_category_engines)) {
        if (preferences.engines.isEmpty()) SettingsRow(stringResource(R.string.search_empty_engines))
        preferences.engines.forEach { engine ->
            SettingsRow(engine.name, stringResource(engine.descriptionRes), icon = engineIcon, onClick = { onEdit(SettingsDestination.SearchEditor(engine.id, adding = false)) })
        }
        SettingsRow(stringResource(R.string.settings_add_search_engine_title), icon = Icons.Outlined.Add, onClick = onAdd)
    }
}

@Composable
private fun SearchDefaultEngineNote(preferences: SearchScreenState.Loaded?) {
    if (preferences == null) return
    val text = stringResource(
        if (preferences.defaultEngine == null) R.string.search_note_select_default
        else R.string.search_note_default_only,
    )
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}
