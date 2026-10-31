package com.zoffl.mybot.ui.main

import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.koin.compose.koinInject
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.AppStateService
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.ui.ModelReadiness
import com.zoffl.mybot.ui.components.LoadingLayer
import androidx.compose.ui.res.painterResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    onOpenChat: () -> Unit,
    onSelectProject: (Destination.Chat) -> Unit,
    onNewProject: () -> Unit,
    onOpenSettings: () -> Unit,
    onDeviceControlSettings: () -> Unit,
    onModelSettings: () -> Unit,
    onScreenCredentialSettings: () -> Unit,
    onSearchSettings: () -> Unit,
    appStateService: AppStateService = koinInject(),
    settings: WebSearch = koinInject(),
    model: MainViewModel = koinViewModel(parameters = { parametersOf(appStateService, settings) }),
) {
    val state by model.state.collectAsState()
    val appState = state.appState
    val projects = appState.projects
    val notice = appState.providerFailure
    val readiness = appState.readiness
    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background, scrolledContainerColor = MaterialTheme.colorScheme.background),
                title = { Text(BuildConfig.APP_NAME) },
                navigationIcon = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
        floatingActionButton = {
            if (readiness.ready) {
                FloatingActionButton(onClick = { onNewProject() }) {
                    Icon(Icons.Default.Add, contentDescription = "New project")
                }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
            Column(Modifier.fillMaxSize()) {
                notice?.let {
                    Text(
                        it,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                state.searchError?.let {
                    Text(it, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
                    if (!readiness.model) {
                        item {
                            ModelSetupCard(onModelSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), true)
                        }
                    }
                    if (!readiness.adb) {
                        item {
                            DeviceControlAccessCard(onDeviceControlSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                        }
                    }
                    if (!readiness.credential) {
                        item { ScreenCredentialCard(onScreenCredentialSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                    }
                    if (state.showSearchSetup) {
                        item { SearchSetupCard(onSearchSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                    }
                    if (readiness.ready) {
                        item {
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
                                headlineContent = { Text("Open chat") },
                                leadingContent = { Icon(painterResource(R.drawable.ic_chat), contentDescription = null) },
                                modifier = Modifier.clickable(enabled = true, onClick = onOpenChat),
                            )
                        }
                        items(projects.projects, key = { it.id }) { project ->
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
                                headlineContent = { Text(project.name) },
                                leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
                                modifier = Modifier.clickable(enabled = true) { onSelectProject(Destination.Chat(project.id)) },
                            )
                        }
                    }
                }
            }
            LoadingLayer(
                appState.modelReadiness == ModelReadiness.Loading || appState.credentialStatus == CredentialStatus.Loading ||
                    !appState.searchSettings.loaded && state.searchError == null,
                Modifier.matchParentSize(),
            )
        }
    }
}
