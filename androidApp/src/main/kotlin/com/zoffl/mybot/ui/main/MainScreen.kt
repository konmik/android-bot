package com.zoffl.mybot.ui.main

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.PermissionRequest
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.components.AppIconButton
import com.zoffl.mybot.ui.components.TopBarLoadingSlot
import com.zoffl.mybot.ui.components.asString
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

private fun nextMissingPermission(
    candidates: List<AppPermission>,
    missing: Collection<AppPermission>,
): AppPermission? = candidates.firstOrNull { it in missing }

private fun remainingAfter(
    candidates: List<AppPermission>,
    current: AppPermission,
): List<AppPermission> = candidates.dropWhile { it != current }.drop(1)

private fun shouldShowPermissionRationale(
    activity: Activity,
    permission: AppPermission,
): Boolean {
    val request = permission.request
    if (request !is PermissionRequest.Runtime) return false
    return activity.shouldShowRequestPermissionRationale(request.name)
}

private fun launchRuntimePermission(
    name: String,
    runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>?,
) {
    runtimeLauncher?.launch(name)
}

private fun launchSettingsAction(
    activity: Activity,
    action: String,
    settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>?,
) {
    settingsLauncher?.launch(Intent(action, "package:${activity.packageName}".toUri()))
}

private fun executePermissionDecision(
    activity: Activity,
    decision: PermissionLaunchDecision,
    runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>?,
    settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>?,
) {
    if (decision is PermissionLaunchDecision.Runtime) {
        launchRuntimePermission(decision.name, runtimeLauncher)
    } else {
        launchSettingsAction(activity, settingsActionForDecision(decision), settingsLauncher)
    }
}

private fun settingsActionForDecision(decision: PermissionLaunchDecision): String =
    if (decision is PermissionLaunchDecision.Settings) decision.action else Settings.ACTION_APPLICATION_DETAILS_SETTINGS

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MainScreen(
    onOpenChat: () -> Unit,
    onSelectProject: (Destination.Chat) -> Unit,
    onInspectProject: (Destination.ProjectDetails) -> Unit,
    onNewProject: () -> Unit,
    onOpenSettings: () -> Unit,
    onDeviceControlSettings: () -> Unit,
    onModelSettings: () -> Unit,
    onScreenCredentialSettings: () -> Unit,
    onSearchSettings: () -> Unit,
    model: MainViewModel = koinViewModel(),
) {
    val state by model.state.collectAsState()
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    var remainingPermissions by remember { mutableStateOf<List<AppPermission>?>(null) }

    var runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>? = null
    var settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>? = null

    fun launchNextForActivity(currentActivity: Activity, candidates: List<AppPermission>) {
        val currentState = model.state.value.permissions
        val next = nextMissingPermission(candidates, currentState.missing)
        if (next == null) {
            remainingPermissions = null
            return
        }
        remainingPermissions = remainingAfter(candidates, next)
        model.markPermissionRequested(next)
        val rationale = shouldShowPermissionRationale(currentActivity, next)
        val decision = model.decidePermissionLaunch(next, currentState, rationale)
        executePermissionDecision(currentActivity, decision, runtimeLauncher, settingsLauncher)
    }

    fun launchNext(candidates: List<AppPermission>) {
        val currentActivity = activity
        if (currentActivity == null) {
            remainingPermissions = null
            return
        }
        launchNextForActivity(currentActivity, candidates)
    }

    fun onPermissionResult() {
        val rest = remainingPermissions ?: return
        scope.launch {
            model.refreshPermissions()
            launchNext(rest)
        }
    }

    runtimeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onPermissionResult() }
    settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onPermissionResult() }

    Scaffold(
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.background,
                ),
                title = { Text(BuildConfig.APP_NAME, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    AppIconButton(onClick = onOpenSettings) { Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.main_settings)) }
                },
                actions = {
                    TopBarLoadingSlot(state.loading, label = stringResource(R.string.main_checking))
                },
            )
        },
        floatingActionButton = {
            if (state is MainUiState.Ready) {
                FloatingActionButton(onClick = onNewProject) { Icon(Icons.Default.Add, contentDescription = stringResource(R.string.main_new_project)) }
            }
        },
    ) { insets ->
        LazyColumn(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
            contentPadding = PaddingValues(bottom = 88.dp),
        ) {
                if (state.permissions.missing.isNotEmpty()) {
                    item {
                        GrantPermissionsCard(
                            onGrant = {
                                if (remainingPermissions == null) {
                                    scope.launch {
                                        model.refreshPermissions()
                                        launchNext(model.state.value.permissions.missing)
                                    }
                                }
                            },
                            enabled = remainingPermissions == null,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
                when (val current = state) {
                    is MainUiState.Ready -> {
                        item {
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
                                headlineContent = { Text(stringResource(R.string.main_open_chat)) },
                                leadingContent = { Icon(painterResource(R.drawable.ic_chat), contentDescription = null) },
                                modifier = Modifier.clickable(onClick = onOpenChat),
                            )
                        }
                        items(current.projects, key = { it.folder }) { project ->
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
                                headlineContent = { Text(project.name) },
                                leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
                                modifier = Modifier.combinedClickable(
                                    onClick = { onSelectProject(Destination.Chat(project.folder)) },
                                    onLongClick = { onInspectProject(Destination.ProjectDetails(project.folder)) },
                                ),
                            )
                        }
                    }
                    is MainUiState.Setup -> {
                        current.modelSetupError?.let { error ->
                            item { Text(error.asString(), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium) }
                        }
                        current.searchSetupError?.let { error ->
                            item { Text(error, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium) }
                        }
                        if (current.showModelSetup) {
                            item { ModelSetupCard(onModelSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp), true) }
                        }
                        if (current.showDeviceControlSetup) {
                            item { DeviceControlAccessCard(onDeviceControlSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                        }
                        if (current.showScreenCredentialSetup) {
                            item { ScreenCredentialCard(onScreenCredentialSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                        }
                        if (current.showSearchSetup) {
                            item { SearchSetupCard(onSearchSettings, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
                        }
                    }
                }
        }
    }
}
