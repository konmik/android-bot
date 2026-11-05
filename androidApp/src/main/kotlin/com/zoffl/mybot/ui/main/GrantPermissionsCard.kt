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
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.ui.components.SetupCard

@Composable
fun PermissionRequests(state: MainUiState, model: MainViewModel) {
    val activity = checkNotNull(LocalActivity.current)
    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { model.permissionFinished() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { model.permissionFinished() }
    LifecycleResumeEffect(model) {
        model.refreshPermissions()
        onPauseOrDispose { }
    }
    LaunchedEffect(state.grant) {
        val current = state.grant as? PermissionGrant.Launch ?: return@LaunchedEffect
        val permission = current.permission
        val runtimePermission = permission.runtimePermission
        val useSettings = runtimePermission != null && (
            activity.checkSelfPermission(runtimePermission) == PackageManager.PERMISSION_GRANTED ||
                permission in state.permissions.requested && !activity.shouldShowRequestPermissionRationale(runtimePermission)
            )
        model.permissionLaunched()
        when {
            permission == AppPermission.ExactAlarms -> settings.launch(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${activity.packageName}")))
            useSettings -> settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${activity.packageName}")))
            else -> runtime.launch(checkNotNull(runtimePermission))
        }
    }
}

@Composable
fun GrantPermissionsCard(onGrant: () -> Unit, enabled: Boolean, modifier: Modifier = Modifier) {
    SetupCard(
        title = "Grant Permissions",
        description = "Allow the permissions needed for chats, device control, and scheduled tasks.",
        detail = "Android asks for each permission separately.",
        actionLabel = "Grant",
        onAction = onGrant,
        modifier = modifier,
        enabled = enabled,
    )
}
