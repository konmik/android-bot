package com.zoffl.mybot.ui.main

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.core.net.toUri
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.permissions.PermissionRequest
import com.zoffl.mybot.ui.components.SetupCard

sealed interface PermissionGrant {
    data object Idle : PermissionGrant
    data class Launch(val permission: AppPermission, val remaining: List<AppPermission>) : PermissionGrant
    data class AwaitingResult(val permission: AppPermission, val remaining: List<AppPermission>) : PermissionGrant
}

fun nextPermissionGrant(remaining: List<AppPermission>, missing: List<AppPermission>): PermissionGrant {
    val pending = remaining.filter { it in missing }
    return pending.firstOrNull()?.let { PermissionGrant.Launch(it, pending.drop(1)) } ?: PermissionGrant.Idle
}

@Composable
fun PermissionRequests(
    grant: PermissionGrant,
    permissions: AppPermissionState,
    onLaunched: (PermissionGrant.Launch) -> Unit,
    onFinished: (List<AppPermission>) -> Unit,
) {
    val activity = LocalActivity.current ?: return
    val finish = {
        val current = grant as? PermissionGrant.AwaitingResult
        if (current != null) onFinished(current.remaining)
    }
    val runtime = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { finish() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { finish() }
    LaunchedEffect(grant) {
        val current = grant as? PermissionGrant.Launch ?: return@LaunchedEffect
        val permission = current.permission
        onLaunched(current)
        when (val request = permission.request) {
            is PermissionRequest.Settings -> settings.launch(
                Intent(request.action, "package:${activity.packageName}".toUri()),
            )
            is PermissionRequest.Runtime -> {
                val useSettings = permission in permissions.runtimeGranted ||
                    permission in permissions.requested && !activity.shouldShowRequestPermissionRationale(request.name)
                if (useSettings) {
                    settings.launch(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${activity.packageName}".toUri()),
                    )
                } else {
                    runtime.launch(request.name)
                }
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
