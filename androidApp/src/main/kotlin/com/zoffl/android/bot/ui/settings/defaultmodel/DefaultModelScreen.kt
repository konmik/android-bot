package com.zoffl.android.bot.ui.settings.defaultmodel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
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
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.components.SettingsPage
import com.zoffl.android.bot.ui.settings.components.SettingsSearchField
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun DefaultModelScreen(
    model: DefaultModelViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val scope = rememberCoroutineScope()
    var search by rememberSaveable { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    val current = state
    val initialLoading = current is DefaultModelUiState.Loading
    val loading = when (current) {
        DefaultModelUiState.Loading -> true
        is DefaultModelUiState.Loaded -> current.reloading
        is DefaultModelUiState.Failed -> false
    }

    SettingsPage(
        SettingsDestination.DefaultModel(),
        loading = loading,
        loadingTestTag = if (initialLoading) "loading-layer" else "content-reload-progress",
    ) {
        when (current) {
            DefaultModelUiState.Loading -> Unit
            is DefaultModelUiState.Failed -> Text(current.error.asString())
            is DefaultModelUiState.Loaded -> DefaultModelContent(
                state = current,
                search = search,
                saving = saving,
                onSearchChange = { value ->
                    if (!saving) {
                        search = value
                        model.setSearch(value)
                    }
                },
                onSelectScope = { selectedScope ->
                    if (!saving) model.setScope(selectedScope)
                },
                onSelectModel = { ref ->
                    if (saving || current.reloading) return@DefaultModelContent
                    saving = true
                    scope.launch {
                        try {
                            model.select(ref)
                        } finally {
                            saving = false
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun DefaultModelContent(
    state: DefaultModelUiState.Loaded,
    search: String,
    saving: Boolean,
    onSearchChange: (String) -> Unit,
    onSelectScope: (DefaultModelScope) -> Unit,
    onSelectModel: (ModelRef) -> Unit,
) {
    val enabled = !saving
    val canSelect = !saving && !state.reloading
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsSearchField(search, onSearchChange, stringResource(R.string.default_model_search_label), enabled)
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
        state.scope?.let { selectedScope ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppOutlinedButton(onClick = { onSelectScope(DefaultModelScope.All) }, enabled = enabled) {
                    RadioButton(selected = selectedScope == DefaultModelScope.All, onClick = null)
                    Text(stringResource(R.string.default_model_scope_all))
                }
                AppOutlinedButton(onClick = { onSelectScope(DefaultModelScope.Scoped) }, enabled = enabled) {
                    RadioButton(selected = selectedScope == DefaultModelScope.Scoped, onClick = null)
                    Text(stringResource(R.string.default_model_scope_scoped))
                }
            }
        }
        state.refreshError?.let {
            Text(it.asString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        state.diagnostics.forEach {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        state.error?.let {
            Text(it.asString(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f).selectableGroup(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp + navigationBottom),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            items(state.models, key = { "${it.ref.provider}/${it.ref.modelId}" }) { choice ->
                DefaultModelChoiceRow(
                    choice = choice,
                    enabled = canSelect,
                    onSelect = { onSelectModel(choice.ref) },
                )
            }
            if (state.models.isEmpty() && !state.reloading) item {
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

@Composable
private fun DefaultModelChoiceRow(
    choice: DefaultModelChoice,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Surface(
        selected = choice.selected,
        onClick = onSelect,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().semantics { role = Role.RadioButton },
        shape = RoundedCornerShape(16.dp),
        color = if (choice.selected) lerp(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.colorScheme.secondaryContainer, 0.48f) else Color.Transparent,
    ) {
        Row(
            Modifier.heightIn(min = 80.dp).padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = choice.selected, onClick = null)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(choice.name, style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.common_pair_slash, choice.ref.provider, choice.ref.modelId),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (choice.selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
