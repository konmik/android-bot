package com.zoffl.android.bot

import android.app.Application
import android.app.NotificationManager
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 37])
@OptIn(ExperimentalCoroutinesApi::class)
class SessionServiceNotificationTest {
    @Test
    fun returningToTheAppHidesTheNotificationAndRestartsTheNextBackgroundTimeout() = runTest {
        val visibility = AppVisibility(mockDispatchers())
        withTestSessionService(true, visibility = visibility) { controller, _, _, _, _ ->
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
        withTestSessionService(true, visibility = visibility) { controller, _, _, _, _ ->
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
        withTestSessionService(false, visibility = visibility) { controller, _, _, _, _ ->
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
        withTestSessionService(true, visibility = visibility, projectState = projects, providerState = providers) { controller, _, device, _, _ ->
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
                Readiness.Partial(ProviderSetupState.NeedsDefault(ProviderCatalog(), working = true)),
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
        withTestSessionService(false, projectState = projects, providerState = providers) { controller, setup, device, _, _ ->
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
            providers.value = Readiness.Partial(ProviderSetupState.NeedsDefault(ProviderCatalog(), working = true))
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
        withTestSessionService(false, projectState = projects) { controller, _, _, _, _ ->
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
        withTestSessionService(false, providerState = providers) { controller, _, _, _, _ ->
            val notifications = shadowOf(controller.get().getSystemService(NotificationManager::class.java))
            val working = listOf(
                Readiness.Loading,
                Readiness.Partial(ProviderSetupState.NeedsDefault(ProviderCatalog(), working = true)),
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
        withTestSessionService(true) { controller, _, device, _, _ ->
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
        withTestSessionService(true, visibility = visibility) { controller, _, device, _, _ ->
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
}
