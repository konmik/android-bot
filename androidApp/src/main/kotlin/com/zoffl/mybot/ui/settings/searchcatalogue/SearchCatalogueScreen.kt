package com.zoffl.mybot.ui.settings.searchcatalogue

import com.zoffl.mybot.ui.settings.components.SettingsPage

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.zoffl.mybot.stateful.readiness.Readiness
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsSearchField

@Composable
fun SearchCatalogueScreen(onSelect: (SettingsDestination.SearchEditor) -> Unit,
    model: SearchCatalogueViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    val preferences = when (val source = state.search) {
        is Readiness.Ready -> source.state.settings
        is Readiness.Partial -> source.state.settings
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val engineIcon = ImageVector.vectorResource(R.drawable.ic_search_engine)
    SettingsPage(SettingsDestination.SearchCatalogue()) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsSearchField(state.query, model::editQuery, "Search engines")
            state.message?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = model::reload) { Text("Retry") }
            }
            val engines = preferences?.let { settings -> settings.catalogue.filter { it.id !in settings.engines && (it.displayName.contains(state.query, ignoreCase = true) || it.id.contains(state.query, ignoreCase = true)) } }.orEmpty()
            Box(Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    itemsIndexed(engines, key = { _, engine -> engine.id }) { index, engine ->
                        SettingsRow(engine.displayName, when {
                            engine.requiresKey -> "API key required"
                            engine.hasApiKey -> "API key optional"
                            else -> "No API key needed"
                        }, enabled = !state.busy, icon = engineIcon, shape = RoundedCornerShape(
                            topStart = if (index == 0) 20.dp else 4.dp, topEnd = if (index == 0) 20.dp else 4.dp,
                            bottomStart = if (index == engines.lastIndex) 20.dp else 4.dp, bottomEnd = if (index == engines.lastIndex) 20.dp else 4.dp),
                            onClick = { onSelect(SettingsDestination.SearchEditor(engine.id, adding = true)) })
                    }
                    if (!state.busy && state.message == null && engines.isEmpty()) item { Text("No matching engines") }
                }
                ContentReloadProgress(state.busy)
            }
        }
    }
}
