package com.zoffl.android.bot.ui.settings.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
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
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsCategory
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun SearchScreen(
    onAdd: () -> Unit,
    onEdit: (SettingsDestination.SearchEditor) -> Unit,
    model: SearchViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val engineIcon = ImageVector.vectorResource(R.drawable.ic_search_engine)
    SettingsPage(SettingsDestination.Search(), loading = state == SearchScreenState.Loading) {
        val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp + navigationBottom),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            item { Text(stringResource(R.string.search_intro), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            when (val current = state) {
                SearchScreenState.Loading -> Unit
                is SearchScreenState.Unavailable -> item {
                    Text(current.message, color = MaterialTheme.colorScheme.error)
                }
                is SearchScreenState.Loaded -> {
                    item { SearchEnginesCard(current.engines, engineIcon, onAdd, onEdit) }
                    current.footerNoteRes?.let { noteRes ->
                        item {
                            Text(
                                stringResource(noteRes),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchEnginesCard(
    engines: List<SearchEngineRow>,
    engineIcon: ImageVector,
    onAdd: () -> Unit,
    onEdit: (SettingsDestination.SearchEditor) -> Unit,
) {
    SettingsCategory(stringResource(R.string.search_category_engines)) {
        if (engines.isEmpty()) SettingsRow(stringResource(R.string.search_empty_engines))
        engines.forEach { engine ->
            SettingsRow(
                engine.name,
                stringResource(engine.descriptionRes),
                icon = engineIcon,
                onClick = { onEdit(SettingsDestination.SearchEditor(engine.id, adding = false)) },
            )
        }
        SettingsRow(stringResource(R.string.settings_add_search_engine_title), icon = Icons.Outlined.Add, onClick = onAdd)
    }
}
