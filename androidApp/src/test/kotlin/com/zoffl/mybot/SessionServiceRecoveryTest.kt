package com.zoffl.mybot

import com.zoffl.mybot.service.DeviceControlRecoveryReceiver
import com.zoffl.mybot.service.SessionService

import android.app.Application
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationState
import com.zoffl.mybot.stateful.chat.ConversationStatus
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
            assertTrue(service.state.value.available)
        }
    }

    @Test
    fun idleAutoConnectKeepsForegroundAndRestartsWithoutAnActivity() = runTest {
        service(true) { controller, setup, device, _, _ ->
            val service = controller.get()
            val manager = service.getSystemService(NotificationManager::class.java)
            assertNotNull(shadowOf(manager).getNotification(1))
            assertEquals(Service.START_STICKY, service.onStartCommand(null, 0, 1))
            device.value = Readiness.Partial(DeviceControlSetupState())
            runCurrent()
            assertEquals(service.getString(R.string.device_control_connecting, BuildConfig.APP_NAME),
                shadowOf(manager).getNotification(1).extras.getCharSequence("android.text").toString())
            manager.cancel(1)
            assertTrue(service.state.value.available)
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertTrue(setup.value.enabled)
        }
    }

    @Test
    fun changingAutoConnectRefreshesTheRestartPolicyBeforeForegroundIsRemoved() = runTest {
        service(false) { controller, setup, _, _, _ ->
            val service = controller.get()
            val manager = service.getSystemService(NotificationManager::class.java)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(), 0, 1))
            assertNull(shadowOf(manager).getNotification(1))
            setup.value = AdbSetupState(enabled = true)
            runCurrent()
            val enabled = shadowOf(service).nextStartedService
            assertEquals(SessionService::class.java.name, enabled.component?.className)
            assertNotNull(shadowOf(manager).getNotification(1))
            assertEquals(Service.START_STICKY, service.onStartCommand(enabled, 0, 2))
            setup.value = AdbSetupState(enabled = false)
            runCurrent()
            val disabled = shadowOf(service).nextStartedService
            assertEquals(SessionService::class.java.name, disabled.component?.className)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(disabled, 0, 3))
            assertNull(shadowOf(manager).getNotification(1))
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
    fun bootAndPackageReplacementRestoreOnlyEnabledDeviceControl() {
        val enabled = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns enabled
            every { start(any()) } returns Unit
        }
        val app = RuntimeEnvironment.getApplication()
        val receiver = DeviceControlRecoveryReceiver(setup)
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
    fun serviceRecreationUnloadsWorkersAndKeepsProjectContextsUsable() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        val storage = AgentStorage(app)
        val repository = StoredProjectRepository(ProjectStore(app, storage), ChatIdentityStore(app), storage)
        val history = listOf(ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Saved response")), id = "saved"))
        val firstState = MutableStateFlow(ConversationState(ChatState(phase = ChatPhase.Ready, messages = history), ConversationStatus.Active))
        val secondState = MutableStateFlow(firstState.value)
        val first = mockk<ConversationSession> {
            every { state } returns firstState
            every { close() } returns Unit
            coEvery { awaitClosed(any()) } returns Result.Success(Unit)
        }
        val second = mockk<ConversationSession> {
            every { state } returns secondState
            every { close() } returns Unit
            coEvery { awaitClosed(any()) } returns Result.Success(Unit)
        }
        val factory = mockk<ConversationSessionFactory> {
            every { this@mockk.invoke(any()) } returnsMany listOf(first, second)
        }
        val host = mockk<AgentHostGateway> {
            coEvery { retain() } returns Result.Success("service")
            every { release(any()) } returns Unit
        }
        val registry = ProjectSessionRegistry(factory, dispatcher)
        val chats = ProjectChats(repository, host, registry, dispatcher)
        val providersState = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        val providers = mockk<ProviderModelsClient> {
            every { state } returns providersState
            coEvery { load() } returns Result.Success(Unit)
        }
        val credentials = mockk<ScreenCredentials> { coEvery { initialize() } returns Unit }
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val device = mockk<AndroidDeviceControl> { every { state } returns deviceState }
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val original = ServiceController.of(SessionService(chats, providers, credentials, device, setup, host), Intent())
        var originalDestroyed = false
        var recreated: ServiceController<SessionService>? = null
        try {
            original.create()
            runCurrent()
            chats.select(null).assertSuccess()
            runCurrent()
            val id = chats.state.value.chat.sessionId!!
            val context = registry.context(id).assertSuccess()
            assertEquals(history, chats.state.value.chat.messages)
            original.destroy()
            originalDestroyed = true
            runCurrent()
            verify(exactly = 1) { first.close() }
            verify(exactly = 1) { host.release("service") }
            assertSame(context, registry.context(id).assertSuccess())
            assertEquals(history, chats.state.value.chat.messages)
            recreated = ServiceController.of(SessionService(chats, providers, credentials, device, setup, host), Intent())
            recreated.create()
            runCurrent()
            chats.select(null).assertSuccess()
            runCurrent()
            chats.providerContext().assertSuccess()
            coVerify(exactly = 2) { host.retain() }
            verify(exactly = 2) { factory.invoke(any()) }
            assertSame(context, registry.context(id).assertSuccess())
        } finally {
            if (!originalDestroyed) original.destroy()
            recreated?.destroy()
            runCurrent()
            chats.close()
            Dispatchers.resetMain()
        }
    }

    private suspend fun TestScope.service(
        enabled: Boolean,
        action: suspend (ServiceController<SessionService>, MutableStateFlow<AdbSetupState>, MutableStateFlow<DeviceState>, AndroidDeviceControl, AndroidAdbSetup) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val setupState = MutableStateFlow(AdbSetupState(enabled = enabled))
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val providerState = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        val projectState = MutableStateFlow(ProjectChatsState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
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
            coEvery { unload() } returns Result.Success(Unit)
        }
        val host = mockk<AgentHostGateway> {
            coEvery { retain() } returns Result.Success("service")
            every { release(any()) } returns Unit
        }
        val controller = ServiceController.of(SessionService(projects, providers, credentials, device, setup, host), Intent())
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
