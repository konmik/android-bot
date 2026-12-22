package com.zoffl.mybot.ui.settings.providerselection

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
import com.zoffl.mybot.ui.components.asString
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.ui.settings.components.SettingsRow
import com.zoffl.mybot.ui.settings.components.SettingsSearchField
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderSelectionScreen(
    onNavigate: (ProviderRoute) -> Unit,
    onBack: () -> Unit,
    model: ProviderSelectionViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val search = when (val current = state) {
        is ProviderSelectionUiState.Loading -> current.search
        is ProviderSelectionUiState.Loaded -> current.search
        is ProviderSelectionUiState.Failed -> current.search
    }
    val searching = when (val current = state) {
        is ProviderSelectionUiState.Loading -> current.searching
        is ProviderSelectionUiState.Loaded -> current.searching
        is ProviderSelectionUiState.Failed -> current.searching
    }
    val loaded = state as? ProviderSelectionUiState.Loaded
    val filtered = loaded?.providers.orEmpty()
    val error = loaded?.error ?: (state as? ProviderSelectionUiState.Failed)?.error
    val initialLoading = state is ProviderSelectionUiState.Loading

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.providers_add), fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    AppIconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TopBarLoadingSlot(
                        loading = isProviderSelectionLoading(initialLoading, searching),
                        label = stringResource(providerSelectionLoadingLabelRes(initialLoading)),
                        reservedLabel = stringResource(R.string.provider_selection_searching),
                        testTag = providerSelectionLoadingTag(initialLoading),
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).padding(horizontal = 16.dp).padding(top = 16.dp)) {
                SettingsSearchField(search, model::setSearch, stringResource(R.string.provider_selection_search_label))
                error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
                val providerIcon = ImageVector.vectorResource(R.drawable.ic_provider_ai)
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp),
                    contentPadding = PaddingValues(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                        itemsIndexed(filtered, key = { _, provider -> provider.id }) { index, provider ->
                            SettingsRow(
                                provider.name,
                                provider.status.orEmpty(),
                                enabled = !searching && !initialLoading,
                                icon = providerIcon,
                                shape = RoundedCornerShape(
                                    topStart = if (index == 0) 20.dp else 4.dp,
                                    topEnd = if (index == 0) 20.dp else 4.dp,
                                    bottomStart = if (index == filtered.lastIndex) 20.dp else 4.dp,
                                    bottomEnd = if (index == filtered.lastIndex) 20.dp else 4.dp,
                                ),
                                onClick = { onNavigate(ProviderRoute.Editor(provider.id)) },
                            )
                        }
                        if (filtered.isEmpty() && !initialLoading && !searching) item {
                            Text(
                                stringResource(R.string.provider_selection_empty),
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                }
        }
    }
}

private fun isProviderSelectionLoading(initialLoading: Boolean, searching: Boolean): Boolean =
    initialLoading || searching

@StringRes
private fun providerSelectionLoadingLabelRes(initialLoading: Boolean): Int =
    if (initialLoading) R.string.common_loading else R.string.provider_selection_searching

private fun providerSelectionLoadingTag(initialLoading: Boolean): String =
    if (initialLoading) "loading-layer" else "content-reload-progress"
