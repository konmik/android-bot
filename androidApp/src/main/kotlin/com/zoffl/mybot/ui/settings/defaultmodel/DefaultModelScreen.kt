package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.components.SettingsPage
import com.zoffl.mybot.ui.settings.components.SettingsSearchField
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun DefaultModelScreen(
    model: DefaultModelViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    val enabled = !saving
    val loaded = state as? DefaultModelUiState.Loaded
    val catalog = loaded?.catalog
    val initialLoading = state is DefaultModelUiState.Loading
    val loadingModels = loaded != null && (loaded.querying || loaded.catalog.refreshing)
    SettingsPage(
        SettingsDestination.DefaultModel(),
        loading = initialLoading || loadingModels,
        loadingTestTag = if (initialLoading) "loading-layer" else "content-reload-progress",
    ) {
        if (catalog == null) {
            (saveError?.let(UiText::Literal) ?: (state as? DefaultModelUiState.Failed)?.error)?.let { Text(it.asString()) }
            return@SettingsPage
        }
        val error = saveError?.let(UiText::Literal) ?: loaded.error ?: catalog.selectionError?.let(UiText::Literal)
        val canSelect = enabled && !loadingModels
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsSearchField(loaded.search, { saveError = null; model.setQuery(it, loaded.scope) }, stringResource(R.string.default_model_search_label), enabled)
            Column {
                Text(
                    stringResource(R.string.default_model_hint_configured),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.default_model_hint_images),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (catalog.hasScopes) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppOutlinedButton(onClick = { saveError = null; model.setQuery(loaded.search, "all") }, enabled = enabled) {
                    RadioButton(selected = catalog.scope == "all", onClick = null)
                    Text(stringResource(R.string.default_model_scope_all))
                }
                AppOutlinedButton(onClick = { saveError = null; model.setQuery(loaded.search, "scoped") }, enabled = enabled) {
                    RadioButton(selected = catalog.scope == "scoped", onClick = null)
                    Text(stringResource(R.string.default_model_scope_scoped))
                }
            }
            catalog.refreshError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            catalog.diagnostics.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            error?.let {
                Text(it.asString(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).selectableGroup(),
                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                    items(catalog.models, key = { "${it.provider}/${it.modelId}" }) { choice ->
                        val ref = modelRefOf(choice)
                        val selected = ref == catalog.defaultModel
                        Surface(
                            selected = selected,
                            onClick = {
                                if (!canSelect) return@Surface
                                saving = true
                                saveError = null
                                coroutineScope.launch {
                                    try {
                                        model.select(ref).handleFailure { saveError = it }
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                            enabled = canSelect,
                            modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
                            shape = RoundedCornerShape(16.dp),
                            color = if (selected) lerp(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.colorScheme.secondaryContainer, 0.48f) else Color.Transparent,
                        ) {
                            Row(
                                Modifier.heightIn(min = 80.dp).padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(choice.name, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        stringResource(R.string.common_pair_slash, choice.provider, choice.modelId),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    if (catalog.models.isEmpty()) item {
                        Text(
                            stringResource(R.string.default_model_empty),
                            modifier = Modifier.padding(vertical = 16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
            }
        }
    }
}
