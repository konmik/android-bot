package com.zoffl.mybot.ui.settings.searchcatalogue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsSearchField
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun SearchCatalogueScreen(
    onSelect: (SettingsDestination.SearchEditor) -> Unit,
    model: SearchCatalogueViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    val engineIcon = ImageVector.vectorResource(R.drawable.ic_search_engine)
    val busy = state is SearchCatalogueUiState.Loading
    val message = (state as? SearchCatalogueUiState.Failed)?.message
    val visibleRows = when (val current = state) {
        is SearchCatalogueUiState.Loading -> current.rows
        is SearchCatalogueUiState.Loaded -> current.rows
        is SearchCatalogueUiState.Failed -> emptyList()
    }
    val rows = visibleRows.filter { engine ->
        engine.displayName.contains(query, ignoreCase = true) || engine.id.contains(query, ignoreCase = true)
    }
    SettingsPage(SettingsDestination.SearchCatalogue(), loading = busy, loadingTestTag = "content-reload-progress") {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsSearchField(query, { query = it }, stringResource(R.string.search_catalogue_search_label))
            message?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(rows, key = { _, engine -> engine.id }) { index, engine ->
                    SettingsRow(
                        engine.displayName,
                        stringResource(engine.summaryRes),
                        enabled = !busy,
                        icon = engineIcon,
                        shape = RoundedCornerShape(
                            topStart = if (index == 0) 20.dp else 4.dp,
                            topEnd = if (index == 0) 20.dp else 4.dp,
                            bottomStart = if (index == rows.lastIndex) 20.dp else 4.dp,
                            bottomEnd = if (index == rows.lastIndex) 20.dp else 4.dp,
                        ),
                        onClick = { onSelect(SettingsDestination.SearchEditor(engine.id, adding = true)) },
                    )
                }
                if (!busy && message == null && rows.isEmpty()) item { Text(stringResource(R.string.search_catalogue_empty)) }
            }
        }
    }
}
