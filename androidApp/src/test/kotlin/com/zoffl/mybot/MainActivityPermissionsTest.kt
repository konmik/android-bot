package com.zoffl.mybot

import com.zoffl.mybot.service.SessionService

import android.Manifest
import com.zoffl.mybot.result.assertFailure
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.openChatFromNotification
import com.zoffl.mybot.ui.savedAppBackStack
import java.io.File
import org.koin.androidx.viewmodel.ext.android.getViewModel
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.fixtures.ExternalStorageAccessRule
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.service.adb.AdbPairingService
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingPermission
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingRequest
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.GlobalContext
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class MainActivityPermissionsTest {
    @Test
    fun activityLifecyclePublishesWhetherTheAppIsVisible() = runTest {
        activity { controller ->
            val visibility = GlobalContext.get().get<AppVisibility>()
            assertFalse(visibility.state.value.visible)
            controller.start().resume()
            runCurrent()
            assertTrue(visibility.state.value.visible)
            controller.pause().stop()
            runCurrent()
            assertFalse(visibility.state.value.visible)
            controller.start().resume()
            runCurrent()
            assertTrue(visibility.state.value.visible)
        }
    }

    @get:Rule val storage = ExternalStorageAccessRule()

    @Test
    @Config(sdk = [34, 37])
    fun startupNeverRequestsPermissions() = runTest {
        activity { controller ->
            controller.start().resume()
            runCurrent()
            assertNull(shadowOf(controller.get()).lastRequestedPermission)
        }
    }

    @Test
    fun missingNotificationsBlockPairingWithoutRequestingPermissions() = runTest {
        activity { controller ->
            val activity = controller.get()
            controller.start().resume()
            runCurrent()
            shadowOf(activity.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
            val model = activity.getViewModel<AdbSetupViewModel>()
            model.requestPairing()
            runCurrent()
            assertEquals(
                AdbPairingRequest.Blocked(AdbPairingPermission.Notifications),
                assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest,
            )
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertTrue(generateSequence { shadowOf(activity).nextStartedService }
                .none { it.component?.className == AdbPairingService::class.java.name })
        }
    }

    @Test
    @Config(sdk = [37])
    fun missingLocalNetworkAccessBlocksPairingWithoutRequestingPermissions() = runTest {
        activity(notificationsGranted = true) { controller ->
            val activity = controller.get()
            controller.start().resume()
            runCurrent()
            val model = activity.getViewModel<AdbSetupViewModel>()
            model.requestPairing()
            runCurrent()
            assertEquals(
                AdbPairingRequest.Blocked(AdbPairingPermission.LocalNetwork),
                assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest,
            )
            assertNull(shadowOf(activity).lastRequestedPermission)
            assertTrue(generateSequence { shadowOf(activity).nextStartedService }
                .none { it.component?.className == AdbPairingService::class.java.name })
        }
    }

    @Test
    fun grantedNotificationsAllowPairingWithoutRequestingPermissions() = runTest {
        activity(notificationsGranted = true) { controller ->
            val activity = controller.get()
            val model = activity.getViewModel<AdbSetupViewModel>()
            model.requestPairing()
            runCurrent()
            assertEquals(
                AdbPairingRequest.Idle,
                assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest,
            )
            val service = shadowOf(activity).nextStartedService
            assertEquals(AdbPairingService.START, service.action)
            assertEquals(AdbPairingService::class.java.name, service.component?.className)
            assertNull(shadowOf(activity).lastRequestedPermission)
        }
    }

    @Test
    fun savedAppBackStackInitializesUpdatesAndRestoresWithoutReplayingLaunchIntent() {
        var initialCalls = 0
        fun stack(controller: ActivityController<ComponentActivity>, initial: Destination?): NavBackStack<NavKey> {
            val backStack by controller.get().savedAppBackStack {
                initialCalls++
                initial
            }
            return backStack
        }
        val first = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val firstStack = stack(first, Destination.Chat("first"))
        assertEquals(listOf(Destination.Main(), Destination.Chat("first")), firstStack.toList())
        assertEquals(1, initialCalls)

        firstStack.openChatFromNotification(Destination.Chat("second"))
        assertEquals(listOf(Destination.Main(), Destination.Chat("second")), firstStack.toList())

        val state = Bundle()
        first.saveInstanceState(state)
        first.destroy()

        val recreated = Robolectric.buildActivity(ComponentActivity::class.java).create(state)
        val restoredStack = stack(recreated, Destination.Chat("first"))
        assertEquals(listOf(Destination.Main(), Destination.Chat("second")), restoredStack.toList())
        assertEquals(1, initialCalls)

        restoredStack.removeLastOrNull()
        val afterBack = Bundle()
        recreated.saveInstanceState(afterBack)
        recreated.destroy()

        val third = Robolectric.buildActivity(ComponentActivity::class.java).create(afterBack)
        val afterBackStack = stack(third, Destination.Chat("first"))
        assertEquals(listOf(Destination.Main()), afterBackStack.toList())
        assertEquals(1, initialCalls)
        third.destroy()
    }

    @Test
    fun unreadableScheduledTasksShowAnErrorWithoutPreventingServiceStartup() = runTest {
        activity(corruptSchedules = true) { controller ->
            GlobalContext.get().get<ScheduleTasks>().resume().assertFailure()
            controller.start()
            runCurrent()
            assertEquals(SessionService::class.java.name, shadowOf(controller.get()).nextStartedService.component?.className)
            assertEquals("not-json", File(RuntimeEnvironment.getApplication().filesDir, "scheduled-tasks.json").readText())
        }
    }

    private suspend fun TestScope.activity(
        notificationsGranted: Boolean = false, corruptSchedules: Boolean = false,
        action: suspend (ActivityController<MainActivity>) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockDispatchers(dispatcher)
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        if (corruptSchedules) File(app.filesDir, "scheduled-tasks.json").writeText("not-json")
        if (notificationsGranted) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.applicationInfo.nativeLibraryDir = app.cacheDir.absolutePath
        val container = startKoin {
            androidContext(app)
            modules(sharedModule(), deviceModule(), viewModelModule(), module {
                single { dispatchers }
            })
        }
        val controller = ActivityController.of(MainActivity(container.koin.get(), container.koin.get(), container.koin.get(), container.koin.get()), Intent(app, MainActivity::class.java))
        try {
            controller.create()
            action(controller)
        } finally {
            controller.get().viewModelStore.clear()
            container.koin.get<ProjectSessionRegistry>().unloadAll().assertSuccess()
            container.koin.get<ProviderModelsClient>().close()
            runCurrent()
            controller.close()
            stopKoin()
            Dispatchers.resetMain()
        }
    }
}
