package com.zoffl.mybot

import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostRetentionId
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.hostEventEnvelope
import com.zoffl.mybot.gateway.runtime.toJsonObject
import com.zoffl.mybot.gateway.runtime.chatMessageText
import com.zoffl.mybot.gateway.runtime.AgentInstaller
import com.zoffl.mybot.service.SessionService
import com.zoffl.mybot.service.SystemEventReceiver
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.util.appJson

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.device.VirtualScreenSettingsState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import com.zoffl.mybot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 37])
@OptIn(ExperimentalCoroutinesApi::class)
class SessionServiceRecoveryTest {
    @Test
    fun disabledRecoveryAndStickyRestartsStopWithoutWaitingForForeground() = runTest {
        for (intent in listOf(Intent("com.zoffl.mybot.RECOVER_DEVICE_CONTROL"), null)) {
            service(false) { controller, _, _, _, _ ->
                val service = controller.get()
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 17))
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertNull(shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(1))
            }
        }
    }

    @Test
    fun disabledNormalStartsKeepMonitoringForUserWork() = runTest {
        service(false) { controller, _, _, _, _ ->
            val service = controller.get()
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 17))
            assertFalse(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun idleAutoConnectRestartsWithoutAnActivity() = runTest {
        service(true) { controller, setup, device, _, _ ->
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
    fun changingAutoConnectRefreshesTheRestartPolicyBeforeTheIdleNotificationExpires() = runTest {
        val visibility = AppVisibility(mockDispatchers()).apply { setVisible(true) }
        service(false, visibility = visibility) { controller, setup, _, _, _ ->
            val service = controller.get()
            val manager = service.getSystemService(NotificationManager::class.java)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
            assertNull(shadowOf(manager).getNotification(1))
            setup.value = AdbSetupState(enabled = true)
            runCurrent()
            val enabled = shadowOf(service).nextStartedService
            assertEquals(SessionService::class.java.name, enabled.component?.className)
            assertNull(shadowOf(manager).getNotification(1))
            assertEquals(Service.START_STICKY, service.onStartCommand(enabled, 0, 2))
            setup.value = AdbSetupState(enabled = false)
            runCurrent()
            val disabled = shadowOf(service).nextStartedService
            assertEquals(SessionService::class.java.name, disabled.component?.className)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(disabled, 0, 3))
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
        service(true) { controller, setup, _, _, _ ->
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
        service(true) { controller, _, device, _, _ ->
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
        service(true) { controller, _, device, _, _ ->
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
    fun returningToTheAppHidesTheNotificationAndRestartsTheNextBackgroundTimeout() = runTest {
        val visibility = AppVisibility(mockDispatchers())
        service(true, visibility = visibility) { controller, _, _, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            advanceTimeBy(5.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            visibility.setVisible(true)
            runCurrent()
            assertNull(notifications.getNotification(1))
            advanceTimeBy(10.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            visibility.setVisible(false)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(4.minutes)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            visibility.setVisible(true)
            runCurrent()
            assertNull(notifications.getNotification(1))
            advanceTimeBy(2.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            visibility.setVisible(false)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(299999.milliseconds)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertNull(notifications.getNotification(1))
        }
    }

    @Test
    fun aBriefAppVisitRestartsTheBackgroundGrace() = runTest {
        val visibility = AppVisibility(mockDispatchers())
        service(true, visibility = visibility) { controller, _, _, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            advanceTimeBy(5.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            visibility.setVisible(true)
            visibility.setVisible(false)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(4.minutes)
            runCurrent()
            visibility.setVisible(false)
            runCurrent()
            advanceTimeBy(59999.milliseconds)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertNull(notifications.getNotification(1))
        }
    }

    @Test
    fun theIdleVisibleAppHidesItsNotificationWithoutAdb() = runTest {
        val visibility = AppVisibility(mockDispatchers()).apply { setVisible(true) }
        service(false, visibility = visibility) { controller, _, _, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            advanceTimeBy(10.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            visibility.setVisible(false)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(5.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            visibility.setVisible(true)
            runCurrent()
            assertNull(notifications.getNotification(1))
        }
    }

    @Test
    fun visibleAppKeepsTheNotificationHiddenDuringAnyWorkAndHidesItImmediatelyOnReturn() = runTest {
        val visibility = AppVisibility(mockDispatchers()).apply { setVisible(true) }
        val projects = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.Ready()))
        val providers = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        service(true, visibility = visibility, projectState = projects, providerState = providers) { controller, _, device, _, _ ->
            val service = controller.get()
            val notifications = shadowOf(service.getSystemService(NotificationManager::class.java))
            for (phase in listOf(ChatPhase.Starting, ChatPhase.Responding, ChatPhase.Finishing)) {
                projects.value = projects.value.copy(lifecycle = phase)
                runCurrent()
                assertNull(notifications.getNotification(1))
                advanceTimeBy(10.minutes)
                runCurrent()
                assertNull(notifications.getNotification(1))
            }
            projects.value = projects.value.copy(lifecycle = null)
            for (state in listOf(
                Readiness.Loading,
                Readiness.Partial(ProviderSetupState(working = true)),
                Readiness.Ready(ProviderSessionState(ProviderCatalog(), AvailableModel("provider", "model", "Model"), working = true)),
            )) {
                providers.value = state
                runCurrent()
                assertNull(notifications.getNotification(1))
            }
            providers.value = Readiness.NotSetUp
            for (state in listOf(
                Readiness.Ready(DeviceControlState(active = true)),
                Readiness.Partial(DeviceControlSetupState(active = true)),
            )) {
                device.value = state
                runCurrent()
                assertNull(notifications.getNotification(1))
            }
            visibility.setVisible(false)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            advanceTimeBy(10.minutes)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            visibility.setVisible(true)
            runCurrent()
            assertNull(notifications.getNotification(1))
            advanceTimeBy(10.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
        }
    }

    @Test
    fun notificationTextDescribesTheCurrentWorkAndIdleGracePeriod() = runTest {
        val projects = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.Ready()))
        val providers = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        service(false, projectState = projects, providerState = providers) { controller, setup, device, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            fun text() = notifications.getNotification(1).extras.getCharSequence("android.text").toString()
            assertEquals("Idle", text())
            projects.value = projects.value.copy(lifecycle = ChatPhase.Starting)
            runCurrent()
            assertEquals("Working", text())
            for (phase in listOf(ChatPhase.Responding, ChatPhase.Finishing)) {
                projects.value = projects.value.copy(lifecycle = phase)
                runCurrent()
                assertEquals("Working", text())
            }
            projects.value = projects.value.copy(lifecycle = null)
            runCurrent()
            assertEquals("Idle", text())
            providers.value = Readiness.Loading
            runCurrent()
            assertEquals("Working", text())
            providers.value = Readiness.Partial(ProviderSetupState(working = true))
            runCurrent()
            assertEquals("Working", text())
            providers.value = Readiness.Ready(ProviderSessionState(ProviderCatalog(), AvailableModel("provider", "model", "Model"), working = true))
            runCurrent()
            assertEquals("Working", text())
            providers.value = Readiness.NotSetUp
            device.value = Readiness.Ready(DeviceControlState(active = true))
            runCurrent()
            assertEquals("Working", text())
            device.value = Readiness.Ready(DeviceControlState())
            setup.value = AdbSetupState(enabled = true)
            runCurrent()
            assertEquals("Idle", text())
            device.value = Readiness.Partial(DeviceControlSetupState())
            runCurrent()
            assertEquals("Idle", text())
            setup.value = AdbSetupState()
            runCurrent()
            assertEquals("Idle", text())
        }
    }

    @Test
    fun anyProjectWorkCancelsTheTimeoutAndRestoresAHiddenNotification() = runTest {
        val projects = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.Ready()))
        service(false, projectState = projects) { controller, _, _, _, _ ->
            val service = controller.get()
            val notifications = shadowOf(service.getSystemService(NotificationManager::class.java))
            for (phase in listOf(ChatPhase.Starting, ChatPhase.Responding, ChatPhase.Finishing)) {
                projects.value = projects.value.copy(lifecycle = phase)
                runCurrent()
                assertNotNull(notifications.getNotification(1))
                advanceTimeBy(10.minutes)
                runCurrent()
                assertNotNull(notifications.getNotification(1))
            }
            projects.value = projects.value.copy(lifecycle = null)
            runCurrent()
            advanceTimeBy(4.minutes)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            projects.value = projects.value.copy(lifecycle = ChatPhase.Responding)
            runCurrent()
            advanceTimeBy(2.minutes)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
            projects.value = projects.value.copy(lifecycle = null)
            runCurrent()
            advanceTimeBy(5.minutes)
            runCurrent()
            assertNull(notifications.getNotification(1))
            projects.value = projects.value.copy(lifecycle = ChatPhase.Responding)
            runCurrent()
            assertNotNull(notifications.getNotification(1))
        }
    }

    @Test
    fun providerWorkAndLoadingKeepTheNotificationUntilFiveMinutesAfterTheyFinish() = runTest {
        val providers = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        service(false, providerState = providers) { controller, _, _, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            val working = listOf(
                Readiness.Loading,
                Readiness.Partial(ProviderSetupState(working = true)),
                Readiness.Ready(ProviderSessionState(ProviderCatalog(), AvailableModel("provider", "model", "Model"), working = true)),
            )
            for (state in working) {
                providers.value = state
                runCurrent()
                advanceTimeBy(10.minutes)
                runCurrent()
                assertNotNull(notifications.getNotification(1))
                providers.value = Readiness.NotSetUp
                runCurrent()
                advanceTimeBy(4.minutes)
                runCurrent()
                assertNotNull(notifications.getNotification(1))
                advanceTimeBy(1.minutes)
                runCurrent()
                assertNull(notifications.getNotification(1))
            }
        }
    }

    @Test
    fun activeDeviceControlRestoresTheNotificationAndPreventsHiding() = runTest {
        service(true) { controller, _, device, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            val working = listOf(
                Readiness.Ready(DeviceControlState(active = true)),
                Readiness.Partial(DeviceControlSetupState(active = true)),
            )
            for (state in working) {
                advanceTimeBy(5.minutes)
                runCurrent()
                assertNull(notifications.getNotification(1))
                device.value = state
                runCurrent()
                assertNotNull(notifications.getNotification(1))
                advanceTimeBy(10.minutes)
                runCurrent()
                assertNotNull(notifications.getNotification(1))
                device.value = Readiness.Ready(DeviceControlState())
                runCurrent()
            }
        }
    }

    @Test
    fun destroyingTheServiceCancelsNotificationTrackingAndItsIdleTimeout() = runTest {
        val visibility = AppVisibility(mockDispatchers())
        service(true, visibility = visibility) { controller, _, device, _, _ ->
            val service = controller.get()
            val notifications = shadowOf(service.getSystemService(NotificationManager::class.java))
            advanceTimeBy(4.minutes)
            runCurrent()
            controller.destroy()
            assertNull(notifications.getNotification(1))
            advanceTimeBy(10.minutes)
            visibility.setVisible(true)
            device.value = Readiness.Ready(DeviceControlState(active = true))
            runCurrent()
            assertNull(notifications.getNotification(1))
        }
    }

    @Test
    fun notificationStopEndsDeviceActivityWithoutDisablingRecovery() = runTest {
        service(true) { controller, setup, device, control, adb ->
            val service = controller.get()
            device.value = Readiness.Ready(DeviceControlState(active = true))
            runCurrent()
            assertEquals(Service.START_STICKY, service.onStartCommand(Intent("com.zoffl.mybot.STOP_DEVICE_CONTROL"), 0, 1))
            verify(exactly = 1) { control.stop() }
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
        val receiver = SystemEventReceiver(schedules, installer, setup, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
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
    fun bootRecoveryHandlesForegroundStartNotAllowedWithoutCrashing() = runTest {
        val enabled = MutableStateFlow(AdbSetupState(enabled = true))
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns enabled
            coEvery { start() } returns true
        }
        val context = mockk<Context> {
            every { packageName } returns "com.zoffl.mybot"
            every { startForegroundService(any()) } throws ForegroundServiceStartNotAllowedException("Blocked")
        }
        val schedules = mockk<ScheduleTasks> { coEvery { restore() } returns Result.Success(Unit) }
        val installer = mockk<AgentInstaller> { coEvery { refreshTimezones() } returns Result.Success(Unit) }
        val receiver = SystemEventReceiver(schedules, installer, setup, mockDispatchers(UnconfinedTestDispatcher(testScheduler)))
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        verify(exactly = 1) { context.startForegroundService(any()) }
    }

    @Test
    fun serviceRecreationUnloadsWorkersAndKeepsProjectContextsUsable() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val workers = mutableMapOf<HostSessionKey, Channel<Result<JsonObject, String>>>()
        val owners = mutableMapOf<HostSessionKey, String>()
        val device = DeviceTestOwners(dispatcher).deviceControl
        val snapshot = appJson.parseToJsonElement(
            """{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[{"type":"text","text":"Saved response"}],"id":"saved"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""",
        ).jsonObject
        val retention = HostRetentionId(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { retain() } returns Result.Success(retention)
            every { release(any()) } returns Unit
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                val id = HostSessionKey(workers.size.toLong() + 1L)
                val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
                workers[id] = events
                owners[id] = thirdArg()
                check(events.trySend(Result.Success(snapshot)).isSuccess)
                Result.Success(id)
            }
            every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().map { it.map(::hostEventEnvelope) } }
            every { closeSession(any()) } answers { workers.getValue(firstArg()).close().let {} }
            coEvery { awaitClosed(any()) } coAnswers {
                owners.remove(firstArg<HostSessionKey>())
                Result.Success(Unit)
            }
        }
        val lock = ProjectLock(mockDispatchers())
        val store = ProjectStore(app, storage, mockDispatchers(dispatcher))
        val registry = ProjectSessionRegistry(host, device, store, mockDispatchers(dispatcher), lock)
        val chats = ProjectChats(store, lock, registry, mockk(), mockDispatchers(dispatcher))
        val providersState = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        val providers = mockk<ProviderModelsClient> {
            every { state } returns providersState
            coEvery { load() } returns Result.Success(Unit)
        }
        val credentials = mockk<ScreenCredentials> { coEvery { initialize() } returns Unit }
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { start() } returns false
        }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            every { state } returns MutableStateFlow(VirtualScreenSettingsState(loaded = true))
            coEvery { ensureLoaded() } returns Unit
        }
        val socketServer = mockk<DeviceSocketServer> { coEvery { start() } returns Result.Success(Unit) }
        val original = ServiceController.of(SessionService(chats, providers, credentials, device, setup, virtualScreenSettings, host, socketServer, mockDispatchers(dispatcher, Dispatchers.Main.immediate), AppVisibility(mockDispatchers())), Intent())
        var originalDestroyed = false
        var recreated: ServiceController<SessionService>? = null
        try {
            original.create()
            runCurrent()
            val cwd = chats.state.value.chat.data.cwd!!
            val context = registry.context(cwd).assertSuccess()
            assertEquals("Saved response", chatMessageText(chats.state.value.chat.data.messages.single()))
            original.destroy()
            originalDestroyed = true
            runCurrent()
            val firstWorker = workers.keys.first()
            coVerify(exactly = 1) { host.awaitClosed(firstWorker) }
            verify(exactly = 1) { host.release(retention) }
            assertSame(context, registry.context(cwd).assertSuccess())
            assertEquals("Saved response", chatMessageText(chats.state.value.chat.data.messages.single()))
            recreated = ServiceController.of(SessionService(chats, providers, credentials, device, setup, virtualScreenSettings, host, socketServer, mockDispatchers(dispatcher, Dispatchers.Main.immediate), AppVisibility(mockDispatchers())), Intent())
            recreated.create()
            runCurrent()
            chats.providerContext().assertSuccess()
            coVerify(exactly = 2) { host.retain() }
            assertEquals(2, workers.size)
            assertSame(context, registry.context(cwd).assertSuccess())
        } finally {
            if (!originalDestroyed) original.destroy()
            recreated?.destroy()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun scheduledTurnAndSelectionRunAfterSessionServiceDestructionWithoutRecreation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val workers = mutableMapOf<HostSessionKey, Channel<Result<JsonObject, String>>>()
        val owners = mutableMapOf<HostSessionKey, String>()
        val device = DeviceTestOwners(dispatcher).deviceControl
        fun snapshot(
            messages: List<JsonObject> = emptyList(),
            isBusy: Boolean = false,
            activity: String = "idle",
        ) = buildJsonObject {
            put("type", "snapshot")
            putJsonObject("data") {
                put("messages", JsonArray(messages))
                put("historyCursor", JsonNull)
                put("hasOlderMessages", false)
                put("isStreaming", false)
                put("isBusy", isBusy)
                put("thinkingLevel", "off")
                put("activity", activity)
                put("activityMessage", "")
            }
        }
        fun textMessage(role: String, text: String, id: String? = null) = buildJsonObject {
            put("role", role)
            if (id != null) put("id", id)
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
        }
        val retention = HostRetentionId(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { retain() } returns Result.Success(retention)
            every { release(any()) } returns Unit
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                val id = HostSessionKey(workers.size.toLong() + 1L)
                val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
                workers[id] = events
                owners[id] = thirdArg()
                check(events.trySend(Result.Success(snapshot())).isSuccess)
                Result.Success(id)
            }
            every { events(any()) } answers { workers.getValue(firstArg()).receiveAsFlow().map { it.map(::hostEventEnvelope) } }
            every { send(any(), any()) } answers {
                val worker = firstArg<HostSessionKey>()
                val command = secondArg<HostCommand<*>>().toJsonObject()
                val type = command.getValue("type").jsonPrimitive.content
                val events = workers.getValue(worker)
                val reply = buildJsonObject {
                    put("id", command.getValue("id").jsonPrimitive.content)
                    put("type", "response")
                    put("command", type)
                    put("success", true)
                }
                when (type) {
                    "clear" -> {
                        check(events.trySend(Result.Success(snapshot())).isSuccess)
                        check(events.trySend(Result.Success(reply)).isSuccess)
                    }
                    "prompt" -> {
                        val prompt = command.getValue("message").jsonPrimitive.content
                        val id = command.getValue("id").jsonPrimitive.content
                        check(events.trySend(Result.Success(reply)).isSuccess)
                        check(events.trySend(Result.Success(snapshot(isBusy = true, activity = "working"))).isSuccess)
                        check(events.trySend(Result.Success(snapshot(listOf(
                            textMessage("user", prompt, "user-$id"),
                            textMessage("assistant", "Done: $prompt", "assistant-$id"),
                        )))).isSuccess)
                    }
                }
                Result.Success(Unit)
            }
            every { closeSession(any()) } answers { workers.getValue(firstArg()).close().let {} }
            coEvery { awaitClosed(any()) } coAnswers {
                owners.remove(firstArg<HostSessionKey>())
                Result.Success(Unit)
            }
        }
        val lock = ProjectLock(mockDispatchers())
        val store = ProjectStore(app, storage, mockDispatchers(dispatcher))
        val registry = ProjectSessionRegistry(host, device, store, mockDispatchers(dispatcher), lock)
        val chats = ProjectChats(store, lock, registry, mockk(), mockDispatchers(dispatcher))
        val providers = mockk<ProviderModelsClient> {
            every { state } returns MutableStateFlow<ProviderState>(Readiness.NotSetUp)
            coEvery { load() } returns Result.Success(Unit)
        }
        val credentials = mockk<ScreenCredentials> { coEvery { initialize() } returns Unit }
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState())
            coEvery { start() } returns false
        }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            every { state } returns MutableStateFlow(VirtualScreenSettingsState(loaded = true))
            coEvery { ensureLoaded() } returns Unit
        }
        val socketServer = mockk<DeviceSocketServer> { coEvery { start() } returns Result.Success(Unit) }
        val service = ServiceController.of(
            SessionService(chats, providers, credentials, device, setup, virtualScreenSettings, host, socketServer, mockDispatchers(dispatcher, Dispatchers.Main.immediate), AppVisibility(mockDispatchers())),
            Intent(),
        )
        var destroyed = false
        try {
            service.create()
            runCurrent()
            val selectedCwd = chats.state.value.chat.data.cwd!!
            service.destroy()
            destroyed = true
            runCurrent()

            assertEquals("Done: Check calendar", chats.runScheduledTurn("/projects/calendar", "Check calendar").assertSuccess())
            assertEquals("Done: Check workspace", chats.runScheduledTurn(selectedCwd, "Check workspace").assertSuccess())

            chats.unload().assertSuccess()
            assertEquals(selectedCwd, chats.select(null).assertSuccess())
        } finally {
            if (!destroyed) service.destroy()
            chats.unload()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private suspend fun TestScope.service(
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
            coEvery { start() } answers { setupState.value.enabled }
        }
        val device = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { stop() } returns Unit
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
        val socketServer = mockk<DeviceSocketServer> { coEvery { start() } returns Result.Success(Unit) }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            every { state } returns MutableStateFlow(VirtualScreenSettingsState(loaded = true))
            coEvery { ensureLoaded() } returns Unit
        }
        val controller = ServiceController.of(
            SessionService(projects, providers, credentials, device, setup, virtualScreenSettings, host, socketServer, mockDispatchers(UnconfinedTestDispatcher(testScheduler), Dispatchers.Main.immediate), visibility),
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
}
