package com.zoffl.mybot.stateful.permissions

import android.Manifest
import android.provider.Settings
import com.zoffl.mybot.gateway.permissions.AndroidPermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface PermissionRequest {
    data class Runtime(val name: String) : PermissionRequest
    data class Settings(val action: String, val name: String) : PermissionRequest
}

val PermissionRequest.permissionName: String
    get() = when (this) {
        is PermissionRequest.Runtime -> name
        is PermissionRequest.Settings -> name
    }

const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

enum class AppPermission(val request: PermissionRequest) {
    Notifications(PermissionRequest.Runtime(Manifest.permission.POST_NOTIFICATIONS)),
    Microphone(PermissionRequest.Runtime(Manifest.permission.RECORD_AUDIO)),
    LocalNetwork(PermissionRequest.Runtime(LOCAL_NETWORK_PERMISSION)),
    ExactAlarms(PermissionRequest.Settings(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Manifest.permission.SCHEDULE_EXACT_ALARM)),
    AllFilesAccess(PermissionRequest.Settings(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Manifest.permission.MANAGE_EXTERNAL_STORAGE)),
}

data class AppPermissionState(
    val missing: List<AppPermission>,
    val requested: Set<AppPermission> = emptySet(),
    val runtimeGranted: Set<AppPermission> = emptySet(),
)

class AppPermissions(private val gateway: AndroidPermissions) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(gateway.read())
    val state: StateFlow<AppPermissionState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.changes().collect { refresh() }
        }
    }

    fun refresh() {
        mutableState.value = gateway.read()
    }

    fun requested(permission: AppPermission) {
        gateway.markRequested(permission)
        mutableState.update { it.copy(requested = it.requested + permission) }
    }
}
