package com.zoffl.android.bot.ui.settings.providerselection

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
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
import androidx.compose.material3.ScaffoldDefaults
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
import com.zoffl.android.bot.R
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.TopBarLoadingSlot
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.ui.settings.components.SettingsRow
import com.zoffl.android.bot.ui.settings.components.SettingsSearchField
import org.koin.compose.viewmodel.koinViewModel

@StringRes
private fun providerSelectionLoadingLabelRes(content: ProviderSelectionContent): Int = when (content) {
    ProviderSelectionContent.Loading, is ProviderSelectionContent.Failed -> R.string.common_loading
    is ProviderSelectionContent.Loaded -> when (content.loading) {
        ProviderSelectionLoading.Searching -> R.string.provider_selection_searching
        ProviderSelectionLoading.Refreshing -> R.string.providers_refreshing
        null -> R.string.provider_selection_searching
    }
}

private fun isProviderSelectionLoading(content: ProviderSelectionContent): Boolean = when (content) {
    ProviderSelectionContent.Loading -> true
    is ProviderSelectionContent.Loaded -> content.loading != null
    is ProviderSelectionContent.Failed -> false
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderSelectionScreen(
    onNavigate: (ProviderRoute) -> Unit,
    onBack: () -> Unit,
    model: ProviderSelectionViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val content = state.content
    val initialLoading = content is ProviderSelectionContent.Loading
    val loading = isProviderSelectionLoading(content)
    val loadingLabelRes = providerSelectionLoadingLabelRes(content)

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top),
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
                        loading = loading,
                        label = stringResource(loadingLabelRes),
                        reservedLabel = stringResource(R.string.provider_selection_searching),
                        testTag = if (initialLoading) "loading-layer" else "content-reload-progress",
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
            SettingsSearchField(
                value = state.search,
                onValueChange = model::setSearch,
                label = stringResource(R.string.provider_selection_search_label),
            )
            ProviderSelectionBody(
                content = content,
                onNavigate = onNavigate,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}

@Composable
private fun ProviderSelectionBody(
    content: ProviderSelectionContent,
    onNavigate: (ProviderRoute) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (content) {
        ProviderSelectionContent.Loading -> Unit
        is ProviderSelectionContent.Failed -> {
            Text(content.error.asString(), color = MaterialTheme.colorScheme.error)
        }
        is ProviderSelectionContent.Loaded -> ProviderSelectionLoadedBody(content, onNavigate, modifier)
    }
}

@Composable
private fun ProviderSelectionLoadedBody(
    content: ProviderSelectionContent.Loaded,
    onNavigate: (ProviderRoute) -> Unit,
    modifier: Modifier,
) {
    content.error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
    ProviderSelectionList(
        providers = content.providers,
        loading = content.loading != null,
        onNavigate = onNavigate,
        modifier = modifier.padding(top = 8.dp),
    )
}

@Composable
private fun ProviderSelectionList(
    providers: List<ProviderSelectionRow>,
    loading: Boolean,
    onNavigate: (ProviderRoute) -> Unit,
    modifier: Modifier = Modifier,
) {
    val providerIcon = ImageVector.vectorResource(R.drawable.ic_provider_ai)
    val navigationBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(
        modifier,
        contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp + navigationBottom),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(providers, key = { _, provider -> provider.id }) { index, provider ->
            SettingsRow(
                provider.name,
                provider.status.orEmpty(),
                enabled = !loading,
                icon = providerIcon,
                shape = RoundedCornerShape(
                    topStart = if (index == 0) 20.dp else 4.dp,
                    topEnd = if (index == 0) 20.dp else 4.dp,
                    bottomStart = if (index == providers.lastIndex) 20.dp else 4.dp,
                    bottomEnd = if (index == providers.lastIndex) 20.dp else 4.dp,
                ),
                onClick = { onNavigate(ProviderRoute.Editor(provider.id)) },
            )
        }
        if (providers.isEmpty() && !loading) {
            item {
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
