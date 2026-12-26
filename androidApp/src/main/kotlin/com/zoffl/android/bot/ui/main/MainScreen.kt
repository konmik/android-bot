package com.zoffl.android.bot.ui.main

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
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.PermissionRequest
import com.zoffl.android.bot.stateful.permissions.PermissionLaunchDecision
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.components.AppIconButton
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

fun runtimePermissionName(permission: AppPermission): String? =
    (permission.request as? PermissionRequest.Runtime)?.name

private fun isRuntimeRationale(activity: Activity, permission: AppPermission): Boolean {
    val name = runtimePermissionName(permission) ?: return false
    return activity.shouldShowRequestPermissionRationale(name)
}

private fun rationalePermissions(activity: Activity): Set<AppPermission> =
    AppPermission.entries.filterTo(mutableSetOf()) { isRuntimeRationale(activity, it) }

private fun launchRuntimePermission(
    name: String,
    runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>?,
): Boolean {
    val launcher = runtimeLauncher ?: return false
    return captureResult({}) { launcher.launch(name); true }.getOrElse { false }
}

private fun launchSettingsAction(
    activity: Activity,
    action: String,
    settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>?,
): Boolean {
    val launcher = settingsLauncher ?: return false
    return captureResult({}) { launcher.launch(Intent(action, "package:${activity.packageName}".toUri())); true }.getOrElse { false }
}

private fun executePermissionDecision(
    activity: Activity,
    decision: PermissionLaunchDecision,
    runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>?,
    settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>?,
): Boolean =
    if (decision is PermissionLaunchDecision.Runtime) {
        launchRuntimePermission(decision.name, runtimeLauncher)
    } else {
        launchSettingsAction(activity, settingsActionForDecision(decision), settingsLauncher)
    }

private fun settingsActionForDecision(decision: PermissionLaunchDecision): String =
    if (decision is PermissionLaunchDecision.Settings) decision.action else Settings.ACTION_APPLICATION_DETAILS_SETTINGS

fun shouldCancelAfterDecision(
    activity: Activity,
    decision: PermissionLaunchDecision?,
    runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>?,
    settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>?,
): Boolean {
    if (decision == null) return false
    return !executePermissionDecision(activity, decision, runtimeLauncher, settingsLauncher)
}

private suspend fun runPermissionStep(
    activity: Activity,
    step: suspend (Set<AppPermission>) -> PermissionLaunchDecision?,
    runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>?,
    settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>?,
    onCancel: () -> Unit,
) {
    var shouldCancel = true
    try {
        val decision = step(rationalePermissions(activity))
        shouldCancel = shouldCancelAfterDecision(activity, decision, runtimeLauncher, settingsLauncher)
    } finally {
        if (shouldCancel) onCancel()
    }
}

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

    var runtimeLauncher: ManagedActivityResultLauncher<String, Boolean>? = null
    var settingsLauncher: ManagedActivityResultLauncher<Intent, ActivityResult>? = null

    fun launchPermissionStep(step: suspend (Set<AppPermission>) -> PermissionLaunchDecision?) {
        val currentActivity = activity
        if (currentActivity == null) {
            model.cancelPermissionGrant()
            return
        }
        scope.launch {
            runPermissionStep(currentActivity, step, runtimeLauncher, settingsLauncher, model::cancelPermissionGrant)
        }
    }

    fun onPermissionResult() {
        launchPermissionStep(model::continuePermissionGrant)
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
            )
        },
        floatingActionButton = {
            if (state is MainUiState.Ready) {
                FloatingActionButton(onClick = onNewProject) { Icon(Icons.Default.Add, contentDescription = stringResource(R.string.main_new_project)) }
            }
        },
    ) { insets ->
        val layoutDirection = LocalLayoutDirection.current
        LazyColumn(
            Modifier.fillMaxSize()
                .padding(
                    start = insets.calculateStartPadding(layoutDirection),
                    top = insets.calculateTopPadding(),
                    end = insets.calculateEndPadding(layoutDirection),
                )
                .consumeWindowInsets(insets),
            contentPadding = PaddingValues(bottom = 88.dp + insets.calculateBottomPadding()),
        ) {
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
                    current.permissionGrant?.let { grant ->
                        item(key = "grant-permissions") {
                            GrantPermissionsCard(
                                onGrant = { launchPermissionStep(model::startPermissionGrant) },
                                enabled = grant == PermissionGrantUiState.Idle,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            )
                        }
                    }
                    items(current.errors) { error ->
                        Text(
                            error.asString(),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    items(current.cards) { card ->
                        val cardModifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                        when (card) {
                            SetupCardKind.Model -> ModelSetupCard(onModelSettings, cardModifier, true)
                            SetupCardKind.DeviceControl -> DeviceControlAccessCard(onDeviceControlSettings, cardModifier)
                            SetupCardKind.ScreenCredential -> ScreenCredentialCard(onScreenCredentialSettings, cardModifier)
                            SetupCardKind.Search -> SearchSetupCard(onSearchSettings, cardModifier)
                        }
                    }
                }
            }
        }
    }
}
