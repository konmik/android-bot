package com.zoffl.mybot.gateway.permissions

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.edit
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.permissions.LOCAL_NETWORK_PERMISSION
import com.zoffl.mybot.stateful.permissions.PermissionRequest
import com.zoffl.mybot.stateful.permissions.permissionName
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

class AndroidPermissions(private val app: Application) {
    private val preferences = app.getSharedPreferences("permission-requests", Context.MODE_PRIVATE)
    private val required = AppPermission.entries.filter { it != AppPermission.LocalNetwork || Build.VERSION.SDK_INT >= 37 }

    fun read(): AppPermissionState = AppPermissionState(
        missing = required.filterNot(::isGranted),
        requested = required.filter { preferences.getBoolean(it.name, false) }.toSet(),
        runtimeGranted = required.filter { permission ->
            val request = permission.request
            request is PermissionRequest.Runtime && isRuntimeGranted(request.name)
        }.toSet(),
    )

    fun markRequested(permission: AppPermission) {
        preferences.edit { putBoolean(permission.name, true) }
    }

    fun changes(): Flow<Unit> = callbackFlow {
        val appOps = app.getSystemService(AppOpsManager::class.java)
        val listener = AppOpsManager.OnOpChangedListener { _, _ ->
            app.mainExecutor.execute { trySend(Unit) }
        }
        required.mapNotNull { AppOpsManager.permissionToOp(it.request.permissionName) }.forEach { operation ->
            appOps.startWatchingMode(operation, app.packageName, listener)
        }
        awaitClose { appOps.stopWatchingMode(listener) }
    }.conflate()

    private fun isGranted(permission: AppPermission): Boolean = when (permission) {
        AppPermission.ExactAlarms -> app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        AppPermission.AllFilesAccess -> Environment.isExternalStorageManager()
        AppPermission.Notifications -> isRuntimeGranted(Manifest.permission.POST_NOTIFICATIONS) &&
            app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        AppPermission.Microphone -> isRuntimeGranted(Manifest.permission.RECORD_AUDIO)
        AppPermission.LocalNetwork -> isRuntimeGranted(LOCAL_NETWORK_PERMISSION)
    }

    private fun isRuntimeGranted(permission: String): Boolean =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
