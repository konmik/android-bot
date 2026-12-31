package com.zoffl.android.bot

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentInstaller
import com.zoffl.android.bot.gateway.runtime.HostRetentionId
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.SessionNotificationTracker
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.device.VirtualScreenSettingsState
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
suspend fun TestScope.withTestSessionService(
    enabled: Boolean,
    visibility: AppVisibility = AppVisibility(mockDispatchers()),
    projectState: MutableStateFlow<ProjectChatsState> = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.NotStarted())),
    providerState: MutableStateFlow<ProviderState> = MutableStateFlow<ProviderState>(Readiness.NotSetUp),
    action: suspend (ServiceController<SessionService>, MutableStateFlow<AdbSetupState>, MutableStateFlow<DeviceState>, AndroidDeviceControl, AndroidAdbSetup) -> Unit,
) {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    val setupState = MutableStateFlow(AdbSetupState(enabled = enabled))
    val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
    val setup = mockk<AndroidAdbSetup> {
        every { state } returns setupState
        coEvery { start() } answers {
            setupState.value = setupState.value.copy(started = true)
            setupState.value.enabled
        }
    }
    val device = mockk<AndroidDeviceControl> {
        every { state } returns deviceState
        coEvery { stop() } returns Unit
    }
    val providers = mockk<ProviderModelsClient> {
        every { state } returns providerState
        coEvery { load() } returns Result.Success(Unit)
    }
    val credentials = mockk<ScreenCredentials> { coEvery { initialize() } returns Unit }
    val projects = mockk<ProjectChats> {
        every { state } returns projectState
        coEvery { restoreSelected() } returns Result.Success("workspace")
        coEvery { unload() } returns Result.Success(Unit)
    }
    val host = mockk<AgentHostGateway> {
        coEvery { retain() } returns Result.Success(HostRetentionId(1L))
        every { release(any()) } returns Unit
    }
    val socketGateway = mockk<DeviceSocketGateway> {
        coEvery { retain() } returns Result.Success(DeviceSocketRetentionId("socket-1"))
        coEvery { release(any()) } just Runs
    }
    val virtualScreenSettings = mockk<VirtualScreenSettings> {
        every { state } returns MutableStateFlow<VirtualScreenSettingsState>(VirtualScreenSettingsState.Loaded(alwaysOn = false))
        coEvery { ensureLoaded() } returns Result.Success(Unit)
    }
    val notificationTracker = SessionNotificationTracker(
        projects,
        providers,
        device,
        visibility,
        mockDispatchers(StandardTestDispatcher(testScheduler)),
    )
    val controller = ServiceController.of(
        SessionService(projects, providers, credentials, device, setup, virtualScreenSettings, host, socketGateway, notificationTracker, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate), mockCrashReporter()),
        Intent(),
    )
    try {
        controller.create()
        runCurrent()
        action(controller, setupState, deviceState, device, setup)
    } finally {
        controller.destroy()
        runCurrent()
        Dispatchers.resetMain()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 37])
@OptIn(ExperimentalCoroutinesApi::class)
class SessionServiceRecoveryTest {
    @Test
    fun disabledRecoveryAndStickyRestartsStopWithoutWaitingForForeground() = runTest {
        for (intent in listOf(Intent("com.zoffl.android.bot.RECOVER_DEVICE_CONTROL"), null)) {
            withTestSessionService(false) { controller, _, _, _, _ ->
                val service = controller.get()
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 17))
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertNull(shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(1))
            }
        }
    }

    @Test
    fun disabledNormalStartsKeepMonitoringForUserWork() = runTest {
        withTestSessionService(false) { controller, _, _, _, _ ->
            val service = controller.get()
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 17))
            assertFalse(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun idleAutoConnectRestartsWithoutAnActivity() = runTest {
        withTestSessionService(true) { controller, setup, device, _, _ ->
            val service = controller.get()
            val manager = service.getSystemService(NotificationManager::class.java)
            val notification = shadowOf(manager).getNotification(1)
            assertNotNull(notification)
            assertEquals(R.drawable.ic_notification, notification.smallIcon.resId)
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
            device.value = Readiness.Partial(DeviceControlSetupState())
            runCurrent()
            assertEquals(service.getString(R.string.session_idle),
                shadowOf(manager).getNotification(1).extras.getCharSequence("android.text").toString())
            manager.cancel(1)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(setup.value.enabled)
        }
    }

    @Test
    fun changingAutoConnectUpdatesObservedRestartPolicyWithoutSelfRestarting() = runTest {
        val visibility = AppVisibility(mockDispatchers()).apply { setVisible(true) }
        withTestSessionService(false, visibility = visibility) { controller, setup, _, _, _ ->
            val service = controller.get()
            val manager = service.getSystemService(NotificationManager::class.java)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
            assertNull(shadowOf(manager).getNotification(1))
            setup.value = AdbSetupState(enabled = true, started = true)
            runCurrent()
            assertNull(shadowOf(service).nextStartedService)
            assertNull(shadowOf(manager).getNotification(1))
            assertEquals(Service.START_STICKY, service.onStartCommand(Intent(), 0, 2))
            setup.value = AdbSetupState(enabled = false, started = true)
            runCurrent()
            assertNull(shadowOf(service).nextStartedService)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 3))
            assertNull(shadowOf(manager).getNotification(1))
            visibility.setVisible(false)
            runCurrent()
            val notification = shadowOf(manager).getNotification(1)
            assertNotNull(notification)
            assertEquals(R.drawable.ic_notification, notification.smallIcon.resId)
            advanceTimeBy(5.minutes)
            runCurrent()
            assertNull(shadowOf(manager).getNotification(1))
        }
    }

    @Test
    fun idleAutoConnectHidesOnlyAfterFiveBackgroundMinutesAndKeepsTheServiceAvailable() = runTest {
        withTestSessionService(true) { controller, setup, _, _, _ ->
            val service = controller.get()
            val notifications = shadowOf(service.getSystemService(NotificationManager::class.java))
            advanceTimeBy(299999.milliseconds)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertNull(notifications.getNotification(1))
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(setup.value.enabled)
        }
    }

    @Test
    fun idleAdbReconnectionAlsoHidesAfterFiveMinutes() = runTest {
        withTestSessionService(true) { controller, _, device, _, _ ->
            val service = controller.get()
            val notifications = shadowOf(service.getSystemService(NotificationManager::class.java))
            device.value = Readiness.Partial(DeviceControlSetupState())
            runCurrent()
            advanceTimeBy(4.minutes)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(1.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
        }
    }

    @Test
    fun idleConnectionChangesDoNotRestartTheTimeoutOrRestoreAHiddenNotification() = runTest {
        withTestSessionService(true) { controller, _, device, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            advanceTimeBy(4.minutes)
            runCurrent()
            device.value = Readiness.Partial(DeviceControlSetupState())
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(1.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            device.value = Readiness.Ready(DeviceControlState())
            runCurrent()
            assertNull(notifications.getNotification(1))
        }
    }

    @Test
    fun notificationStopEndsDeviceActivityWithoutDisablingRecovery() = runTest {
        withTestSessionService(true) { controller, setup, device, control, adb ->
            val service = controller.get()
            device.value = Readiness.Ready(DeviceControlState(active = true))
            runCurrent()
            assertEquals(Service.START_STICKY, service.onStartCommand(Intent("com.zoffl.android.bot.STOP_DEVICE_CONTROL"), 0, 1))
            runCurrent()
            coVerify(exactly = 1) { control.stop() }
            coVerify(exactly = 0) { adb.disconnect().let { } }
            assertTrue(setup.value.enabled)
            device.value = Readiness.Ready(DeviceControlState())
            runCurrent()
            val notification = shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(1)
            assertNotNull(notification)
            assertTrue(notification.actions.isNullOrEmpty())
        }
    }

    @Test
    fun bootAndPackageReplacementRestoreOnlyEnabledDeviceControl() = runTest {
        val enabled = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns enabled
            coEvery { start() } answers { enabled.value.enabled }
        }
        val app = RuntimeEnvironment.getApplication()
        val schedules = mockk<ScheduleTasks> { coEvery { restore() } returns Result.Success(Unit) }
        val installer = mockk<AgentInstaller> { coEvery { refreshTimezones() } returns Result.Success(Unit) }
        val receiver = SystemEventReceiver(schedules, installer, setup, mockDispatchers(UnconfinedTestDispatcher(testScheduler)), mockCrashReporter())
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(app).nextStartedService)
        enabled.value = AdbSetupState(enabled = true)
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            receiver.onReceive(app, Intent(action))
            val started = shadowOf(app).nextStartedService
            assertEquals(SessionService::class.java.name, started.component?.className)
            assertEquals(SessionService.RECOVER_DEVICE_CONTROL, started.action)
        }
        receiver.onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun stickyRestartWaitsForAutoConnectSetupBeforeDecidingToStop() = runTest {
        for (persistedEnabled in listOf(true, false)) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val setupState = MutableStateFlow(AdbSetupState(enabled = false, started = false))
            val loadReady = CompletableDeferred<Boolean>()
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { start() } coAnswers {
                    val enabled = loadReady.await()
                    setupState.value = AdbSetupState(enabled = enabled, started = true)
                    enabled
                }
            }
            val device = mockk<AndroidDeviceControl> {
                every { state } returns MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
                coEvery { stop() } returns Unit
            }
            val providers = mockk<ProviderModelsClient> {
                every { state } returns MutableStateFlow<ProviderState>(Readiness.NotSetUp)
                coEvery { load() } returns Result.Success(Unit)
            }
            val credentials = mockk<ScreenCredentials> { coEvery { initialize() } returns Unit }
            val projects = mockk<ProjectChats> {
                every { state } returns MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.NotStarted()))
                coEvery { restoreSelected() } returns Result.Success("workspace")
                coEvery { unload() } returns Result.Success(Unit)
            }
            val host = mockk<AgentHostGateway> {
                coEvery { retain() } returns Result.Success(HostRetentionId(1L))
                every { release(any()) } returns Unit
            }
            val socketRetention = DeviceSocketRetentionId("socket-1")
            val socketGateway = mockk<DeviceSocketGateway> {
                coEvery { retain() } returns Result.Success(socketRetention)
                coEvery { release(any()) } just Runs
            }
            val virtualScreenSettings = mockk<VirtualScreenSettings> {
                every { state } returns MutableStateFlow<VirtualScreenSettingsState>(VirtualScreenSettingsState.Loaded(alwaysOn = false))
                coEvery { ensureLoaded() } returns Result.Success(Unit)
            }
            val notificationTracker = SessionNotificationTracker(
                projects,
                providers,
                device,
                AppVisibility(mockDispatchers()),
                mockDispatchers(StandardTestDispatcher(testScheduler)),
            )
            val controller = ServiceController.of(
                SessionService(
                    projects, providers, credentials, device, setup, virtualScreenSettings, host, socketGateway,
                    notificationTracker,
                    mockDispatchers(StandardTestDispatcher(testScheduler), Dispatchers.Main.immediate),
                    mockCrashReporter(),
                ),
                Intent(),
            )
            try {
                controller.create()
                val service = controller.get()
                assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
                assertFalse(shadowOf(service).isStoppedBySelf)
                loadReady.complete(persistedEnabled)
                runCurrent()
                assertEquals(!persistedEnabled, shadowOf(service).isStoppedBySelf)
                coVerify(atLeast = 1) { socketGateway.retain() }
            } finally {
                controller.destroy()
                runCurrent()
                coVerify(exactly = 1) { socketGateway.release(socketRetention) }
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun disabledRecoveryDoesNotStopWhenSupersededOrWorking() = runTest {
        val projectState = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.NotStarted()))
        withTestSessionService(false, projectState = projectState) { controller, _, _, _, _ ->
            val service = controller.get()
            projectState.value = projectState.value.copy(lifecycle = ChatPhase.Responding)
            runCurrent()
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 10))
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertNotNull(shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(1))
        }
    }

    @Test
    fun bootRecoveryHandlesForegroundStartNotAllowedWithoutCrashing() = runTest {
        val enabled = MutableStateFlow(AdbSetupState(enabled = true))
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns enabled
            coEvery { start() } returns true
        }
        val context = mockk<Context> {
            every { packageName } returns "com.zoffl.android.bot"
            every { startForegroundService(any()) } throws ForegroundServiceStartNotAllowedException("Blocked")
        }
        val schedules = mockk<ScheduleTasks> { coEvery { restore() } returns Result.Success(Unit) }
        val installer = mockk<AgentInstaller> { coEvery { refreshTimezones() } returns Result.Success(Unit) }
        val receiver = SystemEventReceiver(schedules, installer, setup, mockDispatchers(UnconfinedTestDispatcher(testScheduler)), mockCrashReporter())
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        verify(exactly = 1) { context.startForegroundService(any()) }
    }
}
