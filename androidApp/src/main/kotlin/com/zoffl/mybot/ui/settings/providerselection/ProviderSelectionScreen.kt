package com.zoffl.mybot.ui.settings.providerselection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.components.LoadingLayer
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
    var search by rememberSaveable { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }

    LaunchedEffect(model, search) {
        searching = true
        try {
            model.load(search)
        } finally {
            searching = false
        }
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
                title = { Text("Add provider", fontSize = 22.sp) },
                navigationIcon = {
                    AppIconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(top = 16.dp)) {
                SettingsSearchField(search, { search = it }, "Search providers")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val providerIcon = ImageVector.vectorResource(R.drawable.ic_provider_ai)
                Box(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
                    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                                "No matching providers",
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    LoadingLayer(initialLoading, Modifier.fillMaxWidth().align(Alignment.TopCenter))
                    ContentReloadProgress(searching && !initialLoading)
                }
            }
        }
    }
}
