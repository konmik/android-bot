package com.zoffl.mybot

import android.Manifest
import com.zoffl.mybot.util.assertFailure
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.widget.Toast
import java.io.File
import org.koin.androidx.viewmodel.ext.android.getViewModel
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.ui.adb.AdbPairingService
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.GlobalContext
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowToast
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class MainActivityPermissionsTest {
    @Test
    fun startupRequestsNotificationsOnceAfterDenial() = runTest {
        activity { controller ->
            val activity = controller.get()
            val request = shadowOf(activity).lastRequestedPermission
            assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions)
            controller.start().resume()
            runCurrent()
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode,
                mapOf(Manifest.permission.POST_NOTIFICATIONS to false)))
            assertTrue(activity.getViewModel<AdbSetupViewModel>().state.value.notice.isEmpty())
            controller.pause().stop().destroy()
        }
        activity { controller ->
            assertNull(shadowOf(controller.get()).lastRequestedPermission)
        }
    }

    @Test
    fun deniedNotificationsBlockPairingWithoutAnotherPrompt() = runTest {
        activity { controller ->
            val activity = controller.get()
            val request = shadowOf(activity).lastRequestedPermission
            controller.start().resume()
            runCurrent()
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode,
                mapOf(Manifest.permission.POST_NOTIFICATIONS to false)))
            shadowOf(activity.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
            activity.getViewModel<AdbSetupViewModel>().requestPairing()
            runCurrent()
            assertEquals(request, shadowOf(activity).lastRequestedPermission)
            assertTrue(generateSequence { shadowOf(activity).nextStartedService }
                .none { it.component?.className == AdbPairingService::class.java.name })
            assertEquals(AdbSetupStatusKind.Error, activity.getViewModel<AdbSetupViewModel>().state.value.kind)
        }
    }

    @Test
    fun grantingStartupNotificationsDoesNotStartPairing() = runTest {
        activity { controller ->
            val activity = controller.get()
            val request = shadowOf(activity).lastRequestedPermission
            controller.start().resume()
            runCurrent()
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode,
                mapOf(Manifest.permission.POST_NOTIFICATIONS to true)))
            assertTrue(generateSequence { shadowOf(activity).nextStartedService }
                .none { it.component?.className == AdbPairingService::class.java.name })
            activity.getViewModel<AdbSetupViewModel>().requestPairing()
            assertEquals(AdbPairingService::class.java.name, shadowOf(activity).nextStartedService.component?.className)
        }
    }

    @Test
    @Config(sdk = [37])
    fun startupRequestsNotificationsAndLocalNetworkAccessOnce() = runTest {
        activity { controller ->
            val activity = controller.get()
            val request = shadowOf(activity).lastRequestedPermission
            assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS, "android.permission.ACCESS_LOCAL_NETWORK"),
                request.requestedPermissions)
            controller.start().resume()
            runCurrent()
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode,
                mapOf(Manifest.permission.POST_NOTIFICATIONS to false, "android.permission.ACCESS_LOCAL_NETWORK" to false)))
            controller.pause().stop().destroy()
        }
        activity { controller ->
            val activity = controller.get()
            assertNull(shadowOf(activity).lastRequestedPermission)
            controller.start().resume()
            runCurrent()
            activity.getViewModel<AdbSetupViewModel>().requestPairing()
            runCurrent()
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertTrue(generateSequence { shadowOf(activity).nextStartedService }
                .none { it.component?.className == AdbPairingService::class.java.name })
            assertEquals(AdbSetupStatusKind.Error, activity.getViewModel<AdbSetupViewModel>().state.value.kind)
        }
    }

    @Test
    @Config(sdk = [37])
    fun missingLocalNetworkAccessBlocksPairingWithoutAnotherPrompt() = runTest {
        activity(notificationsGranted = true) { controller ->
            val activity = controller.get()
            val request = shadowOf(activity).lastRequestedPermission
            assertArrayEquals(arrayOf("android.permission.ACCESS_LOCAL_NETWORK"), request.requestedPermissions)
            controller.start().resume()
            runCurrent()
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode,
                mapOf("android.permission.ACCESS_LOCAL_NETWORK" to false)))
            activity.getViewModel<AdbSetupViewModel>().requestPairing()
            runCurrent()
            assertEquals(request, shadowOf(activity).lastRequestedPermission)
            assertTrue(generateSequence { shadowOf(activity).nextStartedService }
                .none { it.component?.className == AdbPairingService::class.java.name })
            val state = activity.getViewModel<AdbSetupViewModel>().state.value
            assertTrue(state.notice.contains("local network"))
            assertEquals(AdbSetupStatusKind.Error, state.kind)
        }
    }

    @Test
    fun grantedNotificationsSkipThePromptAndAllowPairing() = runTest {
        activity(notificationsGranted = true) { controller ->
            val activity = controller.get()
            assertNull(shadowOf(activity).lastRequestedPermission)
            activity.getViewModel<AdbSetupViewModel>().requestPairing()
            val service = shadowOf(activity).nextStartedService
            assertEquals(AdbPairingService.START, service.action)
            assertEquals(AdbPairingService::class.java.name, service.component?.className)
        }
    }

    @Test
    @Config(sdk = [37])
    fun startupGrantDoesNotStartPairingUntilTheUserRequestsIt() = runTest {
        activity(notificationsGranted = true) { controller ->
            val activity = controller.get()
            val request = shadowOf(activity).lastRequestedPermission
            controller.start().resume()
            runCurrent()
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions("android.permission.ACCESS_LOCAL_NETWORK")
            assertTrue(activity.activityResultRegistry.dispatchResult(request.requestCode,
                mapOf("android.permission.ACCESS_LOCAL_NETWORK" to true)))
            assertTrue(generateSequence { shadowOf(activity).nextStartedService }
                .none { it.component?.className == AdbPairingService::class.java.name })
            activity.getViewModel<AdbSetupViewModel>().requestPairing()
            val service = shadowOf(activity).nextStartedService
            assertEquals(AdbPairingService.START, service.action)
            assertEquals(AdbPairingService::class.java.name, service.component?.className)
        }
    }

    @Test
    fun unreadableScheduledTasksShowAnErrorWithoutPreventingServiceStartup() = runTest {
        activity(corruptSchedules = true) { controller ->
            val failure = GlobalContext.get().get<ScheduleTasks>().resume().assertFailure()
            controller.start()
            assertEquals(failure, ShadowToast.getTextOfLatestToast())
            assertEquals(Toast.LENGTH_LONG, checkNotNull(ShadowToast.getLatestToast()).duration)
            assertEquals(SessionService::class.java.name, shadowOf(controller.get()).nextStartedService.component?.className)
            assertEquals("not-json", File(RuntimeEnvironment.getApplication().filesDir, "scheduled-tasks.json").readText())
        }
    }

    private suspend fun TestScope.activity(
        notificationsGranted: Boolean = false, corruptSchedules: Boolean = false,
        action: (ActivityController<MainActivity>) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        fun testDispatcher(): CoroutineDispatcher = dispatcher
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        if (corruptSchedules) File(app.filesDir, "scheduled-tasks.json").writeText("not-json")
        if (notificationsGranted) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.applicationInfo.nativeLibraryDir = app.cacheDir.absolutePath
        val container = startKoin {
            androidContext(app)
            modules(sharedModule(), deviceModule(), viewModelModule(), module {
                singleOf(::testDispatcher)
            })
        }
        val controller = ActivityController.of(MainActivity(container.koin.get<ScheduleTasks>(), container.koin.get<ProviderModelsClient>()), Intent(app, MainActivity::class.java))
        try {
            controller.create()
            action(controller)
        } finally {
            controller.get().viewModelStore.clear()
            container.koin.get<ProjectChats>().close()
            container.koin.get<ProviderModelsClient>().close()
            runCurrent()
            controller.close()
            stopKoin()
            Dispatchers.resetMain()
        }
    }
}
