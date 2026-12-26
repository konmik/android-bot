package com.zoffl.android.bot.ui.settings.searchcatalogue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import com.zoffl.android.bot.ui.settings.components.SettingsSearchField
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun SearchCatalogueScreen(
    onSelect: (SettingsDestination.SearchEditor) -> Unit,
    model: SearchCatalogueViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    val engineIcon = ImageVector.vectorResource(R.drawable.ic_search_engine)
    SettingsPage(
        SettingsDestination.SearchCatalogue(),
        loading = state is SearchCatalogueUiState.Loading,
        loadingTestTag = "content-reload-progress",
    ) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsSearchField(query, { query = it }, stringResource(R.string.search_catalogue_search_label))
            when (val current = state) {
                is SearchCatalogueUiState.Failed -> {
                    Text(current.message.asString(), color = MaterialTheme.colorScheme.error)
                }
                is SearchCatalogueUiState.Loading, is SearchCatalogueUiState.Loaded -> {
                    SearchCatalogueList(
                        rows = when (current) {
                            is SearchCatalogueUiState.Loading -> current.rows
                            is SearchCatalogueUiState.Loaded -> current.rows
                        },
                        query = query,
                        loaded = current is SearchCatalogueUiState.Loaded,
                        engineIcon = engineIcon,
                        onSelect = onSelect,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchCatalogueList(
    rows: List<SearchCatalogueRow>,
    query: String,
    loaded: Boolean,
    engineIcon: ImageVector,
    onSelect: (SettingsDestination.SearchEditor) -> Unit,
    modifier: Modifier = Modifier,
) {
    val filtered = remember(rows, query) {
        rows.filter { engine ->
            engine.displayName.contains(query, ignoreCase = true) || engine.id.contains(query, ignoreCase = true)
        }
    }
    val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(
        modifier,
        contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp + navigationBottom),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(filtered, key = { _, engine -> engine.id }) { index, engine ->
            SettingsRow(
                engine.displayName,
                stringResource(engine.summaryRes),
                enabled = loaded,
                icon = engineIcon,
                shape = RoundedCornerShape(
                    topStart = if (index == 0) 20.dp else 4.dp,
                    topEnd = if (index == 0) 20.dp else 4.dp,
                    bottomStart = if (index == filtered.lastIndex) 20.dp else 4.dp,
                    bottomEnd = if (index == filtered.lastIndex) 20.dp else 4.dp,
                ),
                onClick = { onSelect(SettingsDestination.SearchEditor(engine.id, adding = true)) },
            )
        }
        if (loaded && filtered.isEmpty()) {
            item { Text(stringResource(R.string.search_catalogue_empty)) }
        }
    }
}
