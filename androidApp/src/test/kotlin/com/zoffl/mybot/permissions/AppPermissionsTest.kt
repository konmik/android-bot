package com.zoffl.mybot.permissions

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Build
import com.zoffl.mybot.fixtures.ExternalStorageAccessRule
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 37])
class AppPermissionsTest {
    @get:Rule val storage = ExternalStorageAccessRule()

    @Test fun readsOnlyRequiredUserPermissionsInRequestOrder() {
        val app = RuntimeEnvironment.getApplication()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val access = AppPermissions(app)
        val expected = buildList {
            add(AppPermission.Notifications)
            add(AppPermission.Microphone)
            if (Build.VERSION.SDK_INT >= 37) add(AppPermission.LocalNetwork)
            add(AppPermission.ExactAlarms)
            add(AppPermission.AllFilesAccess)
        }
        assertEquals(expected, access.state.value.missing)
    }

    @Test fun refreshUsesActualGrantsAndDetectsRevocation() {
        val app = RuntimeEnvironment.getApplication()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO,
            "android.permission.ACCESS_LOCAL_NETWORK")
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        storage.granted = true
        val access = AppPermissions(app)
        assertTrue(access.state.value.missing.isEmpty())
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        access.refresh()
        assertEquals(listOf(AppPermission.Microphone), access.state.value.missing)
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        access.refresh()
        assertEquals(listOf(AppPermission.Microphone, AppPermission.ExactAlarms), access.state.value.missing)
        storage.granted = false
        access.refresh()
        assertEquals(listOf(AppPermission.Microphone, AppPermission.ExactAlarms, AppPermission.AllFilesAccess),
            access.state.value.missing)
    }

    @Test fun requestHistoryDoesNotCountAsAGrant() {
        val app = RuntimeEnvironment.getApplication()
        val access = AppPermissions(app)
        access.requested(AppPermission.Notifications)
        assertTrue(AppPermission.Notifications in access.state.value.missing)
        assertTrue(AppPermission.Notifications in AppPermissions(app).state.value.requested)
    }
}
