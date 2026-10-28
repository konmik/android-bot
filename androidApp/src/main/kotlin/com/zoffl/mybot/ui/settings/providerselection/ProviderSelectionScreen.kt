package com.zoffl.mybot.ui.settings.providerselection

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.lifecycle.viewmodel.compose.viewModel

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.ui.settings.components.SettingsSearchField

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProviderSelectionScreen(destination: com.zoffl.mybot.ui.settings.providers.ProviderRoute.Selection, onQuery: (ProviderQuery) -> Unit,
    onSelect: (String) -> Unit, onBack: () -> Unit,
    service: AppStateService = koinInject(),
    model: ProviderSelectionViewModel = viewModel(key = "provider-selection:${destination.method}") { ProviderSelectionViewModel(service, destination.method) }) {
    val appState by model.appState.collectAsState()
    val state by model.state.collectAsState()
    val search = state.search
    val catalog = appState.settingsCatalog ?: return
    val method = destination.method
    androidx.compose.runtime.DisposableEffect(model) { onDispose { model.reset() } }
    LaunchedEffect(search, method) { onQuery(model.query()) }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            TopAppBar(
                title = { Text("Add provider", fontSize = 22.sp) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).padding(horizontal = 16.dp).padding(top = 16.dp)) {
            SettingsSearchField(search, model::editSearch, "Search providers")
            Text(if (method == "oauth") "Sign in with an account" else "Sign in with an API key",
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 20.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val filtered = model.providers(catalog)
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(filtered, key = { it.id }) { provider ->
                    Column(Modifier.fillMaxWidth().clickable { onSelect(provider.id) }.heightIn(min = 72.dp)
                        .padding(horizontal = 8.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(provider.name, style = MaterialTheme.typography.bodyLarge)
                        provider.methods.firstOrNull { it.id == method }?.status?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (filtered.isEmpty()) item {
                    Text("No matching providers", modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
