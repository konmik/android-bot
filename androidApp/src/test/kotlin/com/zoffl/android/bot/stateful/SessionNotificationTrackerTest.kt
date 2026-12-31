package com.zoffl.android.bot.stateful

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.util.AppDispatchers
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionNotificationTrackerTest {
    @Test
    fun hidesAfterFiveIdleMinutesAndRestoresOnWorkOrAppVisit() = runTest {
        val projects = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.Ready()))
        val providers = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        val device = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val visibility = AppVisibility(mockDispatchers())
        val tracker = tracker(mockDispatchers(StandardTestDispatcher(testScheduler)), projects, providers, device, visibility)

        runCurrent()
        assertEquals(SessionNotification.Idle, tracker.state.value)

        advanceTimeBy(4.minutes)
        runCurrent()
        device.value = Readiness.Partial(DeviceControlSetupState())
        runCurrent()
        assertEquals(SessionNotification.Idle, tracker.state.value)

        advanceTimeBy(59999.milliseconds)
        runCurrent()
        assertEquals(SessionNotification.Idle, tracker.state.value)

        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(SessionNotification.Hidden, tracker.state.value)

        device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertEquals(SessionNotification.Hidden, tracker.state.value)

        projects.value = projects.value.copy(lifecycle = ChatPhase.Responding)
        runCurrent()
        assertEquals(SessionNotification.Working(deviceActive = false), tracker.state.value)

        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(SessionNotification.Working(deviceActive = false), tracker.state.value)

        projects.value = projects.value.copy(lifecycle = null)
        runCurrent()
        assertEquals(SessionNotification.Idle, tracker.state.value)

        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(SessionNotification.Hidden, tracker.state.value)

        visibility.setVisible(true)
        visibility.setVisible(false)
        runCurrent()
        assertEquals(SessionNotification.Idle, tracker.state.value)
    }

    @Test
    fun prioritizesDeviceControlAndUpdatesWorkingTextWithoutRestarting() = runTest {
        val projects = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.Ready(), lifecycle = ChatPhase.Starting))
        val providers = MutableStateFlow<ProviderState>(Readiness.Loading)
        val device = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val visibility = AppVisibility(mockDispatchers()).apply { setVisible(true) }
        val tracker = tracker(mockDispatchers(StandardTestDispatcher(testScheduler)), projects, providers, device, visibility)

        runCurrent()
        assertEquals(SessionNotification.Hidden, tracker.state.value)

        visibility.setVisible(false)
        runCurrent()
        assertEquals(SessionNotification.Working(deviceActive = false), tracker.state.value)

        projects.value = projects.value.copy(lifecycle = ChatPhase.Finishing)
        runCurrent()
        assertEquals(SessionNotification.Working(deviceActive = false), tracker.state.value)

        device.value = Readiness.Ready(DeviceControlState(active = true))
        runCurrent()
        assertEquals(SessionNotification.Working(deviceActive = true), tracker.state.value)

        device.value = Readiness.NotSetUp
        projects.value = projects.value.copy(lifecycle = null)
        runCurrent()
        assertEquals(SessionNotification.Working(deviceActive = false), tracker.state.value)

        providers.value = Readiness.Partial(ProviderSetupState.NeedsDefault(ProviderCatalog(), working = true))
        runCurrent()
        assertEquals(SessionNotification.Working(deviceActive = false), tracker.state.value)

        providers.value = Readiness.Ready(ProviderSessionState(ProviderCatalog(), AvailableModel("p", "m", "M"), working = false))
        runCurrent()
        assertEquals(SessionNotification.Idle, tracker.state.value)
    }

    private fun tracker(
        dispatchers: AppDispatchers,
        projects: MutableStateFlow<ProjectChatsState>,
        providers: MutableStateFlow<ProviderState>,
        device: MutableStateFlow<DeviceState>,
        visibility: AppVisibility,
    ) = SessionNotificationTracker(
        session = mockk<ProjectChats> { every { state } returns projects },
        providerSessions = mockk<ProviderModelsClient> { every { state } returns providers },
        deviceControl = mockk<AndroidDeviceControl> { every { state } returns device },
        visibility = visibility,
        dispatchers = dispatchers,
    )
}
