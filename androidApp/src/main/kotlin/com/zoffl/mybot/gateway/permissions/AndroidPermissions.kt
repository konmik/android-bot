package com.zoffl.mybot.gateway.permissions

import com.zoffl.mybot.util.AppDispatchers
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
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.commitChanges
import com.zoffl.mybot.util.flatMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

sealed interface PermissionRequest {
    data class Runtime(val name: String) : PermissionRequest
    data class Settings(val action: String, val name: String) : PermissionRequest
}

fun permissionNameOf(request: PermissionRequest): String = when (request) {
    is PermissionRequest.Runtime -> request.name
    is PermissionRequest.Settings -> request.name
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
    val missing: List<AppPermission> = emptyList(),
    val requested: Set<AppPermission> = emptySet(),
    val runtimeGranted: Set<AppPermission> = emptySet(),
)

class AndroidPermissions(private val app: Application, private val dispatchers: AppDispatchers) {
    private val required = AppPermission.entries.filter { it != AppPermission.LocalNetwork || Build.VERSION.SDK_INT >= 37 }

    suspend fun read(): Result<AppPermissionState, String> = withContext(dispatchers.io) {
        captureResult("Could not check permissions.") {
            val preferences = app.getSharedPreferences("permission-requests", Context.MODE_PRIVATE)
            AppPermissionState(
                missing = required.filterNot(::isGranted),
                requested = required.filter { preferences.getBoolean(it.name, false) }.toSet(),
                runtimeGranted = required.filter { permission ->
                    val request = permission.request
                    request is PermissionRequest.Runtime && isRuntimeGranted(request.name)
                }.toSet(),
            )
        }
    }

    suspend fun markRequested(permission: AppPermission): Result<Unit, String> = withContext(dispatchers.io) {
        captureResult("Could not save permission state.") {
            app.getSharedPreferences("permission-requests", Context.MODE_PRIVATE)
                .commitChanges("Could not save permission state.") { putBoolean(permission.name, true) }
        }.flatMap { it }
    }

    fun changes(): Flow<Unit> = callbackFlow {
        val appOps = app.getSystemService(AppOpsManager::class.java)
        val listener = AppOpsManager.OnOpChangedListener { _, _ ->
            app.mainExecutor.execute { trySend(Unit) }
        }
        var registered = false
        try {
            required.mapNotNull { AppOpsManager.permissionToOp(permissionNameOf(it.request)) }.forEach { operation ->
                appOps.startWatchingMode(operation, app.packageName, listener)
                registered = true
            }
        } catch (cancelled: CancellationException) {
            if (registered) captureResult({}) { appOps.stopWatchingMode(listener) }
            throw cancelled
        } catch (_: Exception) {
            if (registered) captureResult({}) { appOps.stopWatchingMode(listener) }
            close()
            return@callbackFlow
        }
        awaitClose { captureResult({}) { appOps.stopWatchingMode(listener) } }
    }.conflate().flowOn(dispatchers.io)

    private fun isGranted(permission: AppPermission): Boolean = when (permission) {
        AppPermission.ExactAlarms -> isExactAlarmsGranted()
        AppPermission.AllFilesAccess -> Environment.isExternalStorageManager()
        AppPermission.Notifications -> isNotificationsGranted()
        AppPermission.Microphone -> isMicrophoneGranted()
        AppPermission.LocalNetwork -> isLocalNetworkGranted()
    }

    private fun isExactAlarmsGranted(): Boolean = app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun isNotificationsGranted(): Boolean =
        isRuntimeGranted(Manifest.permission.POST_NOTIFICATIONS) &&
            app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun isMicrophoneGranted(): Boolean = isRuntimeGranted(Manifest.permission.RECORD_AUDIO)

    private fun isLocalNetworkGranted(): Boolean = isRuntimeGranted(LOCAL_NETWORK_PERMISSION)

    private fun isRuntimeGranted(permission: String): Boolean =
        app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
