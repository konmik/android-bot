package com.zoffl.mybot.stateful.permissions

import android.Manifest
import android.app.AlarmManager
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

enum class AppPermission(val runtimePermission: String? = null, val settingsAction: String? = null) {
    Notifications(runtimePermission = Manifest.permission.POST_NOTIFICATIONS),
    Microphone(runtimePermission = Manifest.permission.RECORD_AUDIO),
    LocalNetwork(runtimePermission = "android.permission.ACCESS_LOCAL_NETWORK"),
    ExactAlarms(settingsAction = Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM),
    AllFilesAccess(settingsAction = Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION),
}

data class AppPermissionState(val missing: List<AppPermission>, val requested: Set<AppPermission> = emptySet())

class AppPermissions(private val app: Application) {
    private val preferences = app.getSharedPreferences("permission-requests", Context.MODE_PRIVATE)
    private val required = AppPermission.entries.filter { it != AppPermission.LocalNetwork || Build.VERSION.SDK_INT >= 37 }
    private val mutableState = MutableStateFlow<AppPermissionState>(read())
    val state: StateFlow<AppPermissionState> = mutableState.asStateFlow()

    fun refresh() {
        mutableState.value = read()
    }

    fun requested(permission: AppPermission) {
        preferences.edit { putBoolean(permission.name, true) }
        refresh()
    }

    private fun read(): AppPermissionState = AppPermissionState(
        missing = required.filterNot { permission ->
            when (permission) {
                AppPermission.ExactAlarms -> app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
                AppPermission.AllFilesAccess -> Environment.isExternalStorageManager()
                AppPermission.Notifications -> granted(Manifest.permission.POST_NOTIFICATIONS) &&
                    app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
                AppPermission.Microphone, AppPermission.LocalNetwork -> granted(checkNotNull(permission.runtimePermission))
            }
        },
        requested = required.filter { preferences.getBoolean(it.name, false) }.toSet(),
    )

    private fun granted(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}
