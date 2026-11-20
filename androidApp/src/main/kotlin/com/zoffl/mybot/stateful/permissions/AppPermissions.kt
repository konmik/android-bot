package com.zoffl.mybot.stateful.permissions

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.edit
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

sealed interface PermissionRequest {
    val name: String

    data class Runtime(override val name: String) : PermissionRequest
    data class Settings(val action: String, override val name: String) : PermissionRequest
}

private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

enum class AppPermission(val request: PermissionRequest) {
    Notifications(PermissionRequest.Runtime(Manifest.permission.POST_NOTIFICATIONS)),
    Microphone(PermissionRequest.Runtime(Manifest.permission.RECORD_AUDIO)),
    LocalNetwork(PermissionRequest.Runtime(LOCAL_NETWORK_PERMISSION)),
    ExactAlarms(PermissionRequest.Settings(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Manifest.permission.SCHEDULE_EXACT_ALARM)),
    AllFilesAccess(PermissionRequest.Settings(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Manifest.permission.MANAGE_EXTERNAL_STORAGE)),
}

data class AppPermissionState(val missing: List<AppPermission>, val requested: Set<AppPermission> = emptySet())

class AppPermissions(private val app: Application) {
    private val preferences = app.getSharedPreferences("permission-requests", Context.MODE_PRIVATE)
    private val required = AppPermission.entries.filter { it != AppPermission.LocalNetwork || Build.VERSION.SDK_INT >= 37 }
    private val mutableState = MutableStateFlow(AppPermissionState(emptyList()))
    val state: StateFlow<AppPermissionState> = mutableState.asStateFlow()
    init {
        val appOps = app.getSystemService(AppOpsManager::class.java)
        val listener = AppOpsManager.OnOpChangedListener { _, _ -> app.mainExecutor.execute(::refresh) }
        required.mapNotNull { AppOpsManager.permissionToOp(it.request.name) }.forEach { operation ->
            appOps.startWatchingMode(operation, app.packageName, listener)
        }
        refresh()
    }

    fun refresh() {
        mutableState.value = read()
    }

    fun requested(permission: AppPermission) {
        preferences.edit { putBoolean(permission.name, true) }
        mutableState.update { it.copy(requested = it.requested + permission) }
    }

    private fun read(): AppPermissionState = AppPermissionState(
        missing = required.filterNot { permission ->
            when (permission) {
                AppPermission.ExactAlarms -> app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
                AppPermission.AllFilesAccess -> Environment.isExternalStorageManager()
                AppPermission.Notifications -> granted(Manifest.permission.POST_NOTIFICATIONS) &&
                    app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
                AppPermission.Microphone -> granted(Manifest.permission.RECORD_AUDIO)
                AppPermission.LocalNetwork -> granted(LOCAL_NETWORK_PERMISSION)
            }
        },
        requested = required.filter { preferences.getBoolean(it.name, false) }.toSet(),
    )

    private fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
