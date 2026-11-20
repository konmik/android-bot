package com.zoffl.mybot.ui.settings.providerselection

import com.zoffl.mybot.ui.components.ContentReloadProgress
import com.zoffl.mybot.ui.components.LoadingLayer

import androidx.compose.foundation.layout.Box

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import com.zoffl.mybot.R
import com.zoffl.mybot.ui.settings.components.SettingsRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.ui.settings.components.SettingsSearchField
import com.zoffl.mybot.ui.settings.ProviderRoute

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProviderSelectionScreen(
    onNavigate: (ProviderRoute) -> Unit, onBack: () -> Unit,
    model: ProviderSelectionViewModel = koinViewModel()) {
    val state by model.state.collectAsState()
    val search = state.search
    val catalog = state.catalog
    val method = state.method
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Add provider", fontSize = 22.sp) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(top = 16.dp)) {
                SettingsSearchField(search, model::editSearch, "Search providers")
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).selectableGroup()) {
                    ProviderSelectionMethod.entries.forEach { option ->
                        val selected = option == method
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .selectable(selected, role = Role.RadioButton, onClick = { model.selectMethod(option) })
                                .padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Text(option.label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val filtered = catalog?.let { model.providers(it, method) }.orEmpty()
                val providerIcon = ImageVector.vectorResource(R.drawable.ic_provider_ai)
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        itemsIndexed(filtered, key = { _, provider -> provider.id }) { index, provider ->
                            SettingsRow(provider.name, provider.methods.firstOrNull { it.id == method.id }?.status.orEmpty(),
                                enabled = !state.loading, icon = providerIcon, shape = RoundedCornerShape(
                                    topStart = if (index == 0) 20.dp else 4.dp, topEnd = if (index == 0) 20.dp else 4.dp,
                                    bottomStart = if (index == filtered.lastIndex) 20.dp else 4.dp,
                                    bottomEnd = if (index == filtered.lastIndex) 20.dp else 4.dp),
                                onClick = { onNavigate(ProviderRoute.Editor(provider.id, method.id)) })
                        }
                        if (filtered.isEmpty() && (catalog != null || !state.loading)) item {
                            Text("No matching providers", modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    LoadingLayer(state.loading && catalog == null, Modifier.matchParentSize())
                    ContentReloadProgress(state.loading && catalog != null)
                }
            }
        }
    }
}
