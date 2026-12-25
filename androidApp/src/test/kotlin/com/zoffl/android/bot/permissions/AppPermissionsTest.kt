package com.zoffl.android.bot.permissions

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.Manifest
import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Looper
import com.zoffl.android.bot.fixtures.ExternalStorageAccessRule
import com.zoffl.android.bot.gateway.permissions.AndroidPermissions
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import io.mockk.slot
import io.mockk.spyk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 37])
class AppPermissionsTest {
    @get:Rule val storage = ExternalStorageAccessRule()

    @Test fun readsOnlyRequiredUserPermissionsInRequestOrder() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val app = RuntimeEnvironment.getApplication()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val access = AppPermissions(AndroidPermissions(app, mockDispatchers(dispatcher)), mockDispatchers(dispatcher)).apply { initialize() }
        val expected = buildList {
            add(AppPermission.Notifications)
            add(AppPermission.Microphone)
            if (Build.VERSION.SDK_INT >= 37) add(AppPermission.LocalNetwork)
            add(AppPermission.ExactAlarms)
            add(AppPermission.AllFilesAccess)
        }
        assertEquals(expected, access.state.value.missing)
    }

    @Test fun refreshUsesActualGrantsAndDetectsRevocation() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val app = RuntimeEnvironment.getApplication()
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO,
            "android.permission.ACCESS_LOCAL_NETWORK")
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        storage.granted = true
        val access = AppPermissions(AndroidPermissions(app, mockDispatchers(dispatcher)), mockDispatchers(dispatcher)).apply { initialize() }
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

    @Test fun requestHistoryDoesNotCountAsAGrant() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val app = RuntimeEnvironment.getApplication()
        val access = AppPermissions(AndroidPermissions(app, mockDispatchers(dispatcher)), mockDispatchers(dispatcher)).apply { initialize() }
        access.requested(AppPermission.Notifications)
        assertTrue(AppPermission.Notifications in access.state.value.missing)
        val reopened = AppPermissions(AndroidPermissions(app, mockDispatchers(dispatcher)), mockDispatchers(dispatcher)).apply { initialize() }
        assertTrue(AppPermission.Notifications in reopened.state.value.requested)
    }

    @Test fun storageGrantChangesArePublishedWithoutAnActivityResult() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val application = RuntimeEnvironment.getApplication()
        val operation = checkNotNull(AppOpsManager.permissionToOp(Manifest.permission.MANAGE_EXTERNAL_STORAGE))
        val changed = slot<AppOpsManager.OnOpChangedListener>()
        val appOps = mockk<AppOpsManager> {
            every { startWatchingMode(any<String>(), application.packageName, any()) } just Runs
            every { startWatchingMode(operation, application.packageName, capture(changed)) } just Runs
        }
        val app = spyk(application) {
            every { getSystemService(Context.APP_OPS_SERVICE) } returns appOps
        }
        val access = AppPermissions(AndroidPermissions(app, mockDispatchers(dispatcher)), mockDispatchers(dispatcher)).apply { initialize() }
        assertTrue(AppPermission.AllFilesAccess in access.state.value.missing)
        storage.granted = true
        changed.captured.onOpChanged(operation, app.packageName)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(AppPermission.AllFilesAccess in access.state.value.missing)
    }

    @Test fun runtimeGrantedNotificationsStillRequireSettingsWhenDisabledInSystem() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val access = AppPermissions(AndroidPermissions(app, mockDispatchers(dispatcher)), mockDispatchers(dispatcher)).apply { initialize() }
        assertTrue(AppPermission.Notifications in access.state.value.missing)
        assertTrue(AppPermission.Notifications in access.state.value.runtimeGranted)
    }
}
