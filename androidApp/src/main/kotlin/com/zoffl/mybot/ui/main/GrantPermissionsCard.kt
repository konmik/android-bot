package com.zoffl.mybot.ui.main

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.stateful.permissions.PermissionRequest
import com.zoffl.mybot.ui.components.SetupCard

@Composable
fun PermissionRequests(state: MainUiState, model: MainViewModel) {
    val activity = LocalActivity.current ?: return
    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { model.permissionFinished() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { model.permissionFinished() }
    LifecycleResumeEffect(model) {
        model.refreshPermissions()
        onPauseOrDispose { }
    }
    LaunchedEffect(state.grant) {
        val current = state.grant as? PermissionGrant.Launch ?: return@LaunchedEffect
        val permission = current.permission
        model.permissionLaunched()
        when (val request = permission.request) {
            is PermissionRequest.Settings -> settings.launch(Intent(request.action,
                Uri.parse("package:${activity.packageName}")))
            is PermissionRequest.Runtime -> {
                val useSettings = activity.checkSelfPermission(request.name) == PackageManager.PERMISSION_GRANTED ||
                    permission in state.permissions.requested && !activity.shouldShowRequestPermissionRationale(request.name)
                if (useSettings) settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${activity.packageName}")))
                else runtime.launch(request.name)
            }
        }
    }
}

@Composable
fun GrantPermissionsCard(onGrant: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Grant Permissions",
        description = "Allow the permissions needed for chats, device control, scheduled tasks, and file access.",
        detail = "Android asks for each permission separately.",
        actionLabel = "Grant",
        onAction = onGrant,
        modifier = modifier,
        enabled = enabled,
    )
}
