package com.zoffl.mybot.ui.main

import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.zoffl.mybot.ui.Destination
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zoffl.mybot.R
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupPartial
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
    model: MainViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val loading = state.loading
    var grant by remember { mutableStateOf<PermissionGrant>(PermissionGrant.Idle) }
    PermissionRequests(
        grant = grant,
        permissions = state.permissions,
        onLaunched = { current ->
            grant = PermissionGrant.AwaitingResult(current.permission, current.remaining)
            model.markPermissionRequested(current.permission)
        },
        onFinished = { remaining ->
            grant = nextPermissionGrant(remaining, model.refreshPermissions())
        },
    )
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
            if (state.setup is SetupReady) {
                FloatingActionButton(onClick = onNewProject) {
                    Icon(Icons.Default.Add, contentDescription = "New project")
                }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
            LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
                if (state.permissions.missing.isNotEmpty()) {
                    item {
                        GrantPermissionsCard(
                            onGrant = {
                                if (grant == PermissionGrant.Idle) {
                                    val missing = model.refreshPermissions()
                                    grant = nextPermissionGrant(missing, missing)
                                }
                            },
                            enabled = grant == PermissionGrant.Idle,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
                when (val current = state.setup) {
                    is SetupReady -> {
                        item {
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
                                headlineContent = { Text("Open chat") },
                                leadingContent = { Icon(painterResource(R.drawable.ic_chat), contentDescription = null) },
                                modifier = Modifier.clickable(onClick = onOpenChat),
                            )
                        }
                        items(state.projects.projects, key = { it.folder }) { project ->
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
                                headlineContent = { Text(project.name) },
                                leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
                                modifier = Modifier.clickable { onSelectProject(Destination.Chat(project.folder)) },
                            )
                        }
                    }
                    is SetupPartial -> {
                        val setup = current
                        state.modelSetupError?.let { error ->
                            item { Text(error, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium) }
                        }
                        when (val search = setup.search) {
                            is Readiness.Partial -> search.state.error?.let { error ->
                                item { Text(error, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium) }
                            }
                            is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> Unit
                        }
                        if (state.showModelSetup) {
                            item { ModelSetupCard(onModelSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), true) }
                        }
                        when (setup.device) {
                            is Readiness.Ready, Readiness.Loading -> Unit
                            is Readiness.Partial, Readiness.NotSetUp -> item { DeviceControlAccessCard(onDeviceControlSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                        }
                        when (setup.credential) {
                            is Readiness.Ready, Readiness.Loading -> Unit
                            is Readiness.Partial, Readiness.NotSetUp -> item { ScreenCredentialCard(onScreenCredentialSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                        }
                        when (setup.search) {
                            is Readiness.Ready, Readiness.Loading -> Unit
                            is Readiness.Partial, Readiness.NotSetUp -> item { SearchSetupCard(onSearchSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                        }
                    }
                }
            }
            LoadingLayer(loading, Modifier.matchParentSize())
        }
    }
}
