package com.zoffl.mybot.service

import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionNotificationTrackerTest {
    @Test
    fun hidesAfterFiveIdleMinutesAndRestoresOnWorkOrAppVisit() = runTest {
        val projects = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.Ready()))
        val providers = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        val device = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val adb = MutableStateFlow(AdbSetupState(enabled = true))
        val visibility = AppVisibility(mockDispatchers())
        val tracker = tracker(projects, providers, device, adb, visibility)

        backgroundScope.launch { tracker.track() }
        runCurrent()
        assertVisible(R.string.device_control_connected, false, tracker.state.value)

        advanceTimeBy(4.minutes)
        runCurrent()
        device.value = Readiness.Partial(DeviceControlSetupState())
        runCurrent()
        assertVisible(R.string.device_control_connecting, false, tracker.state.value)

        advanceTimeBy(59999.milliseconds)
        runCurrent()
        assertVisible(R.string.device_control_connecting, false, tracker.state.value)

        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertTrue(tracker.state.value is SessionNotification.Hidden)

        device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertTrue(tracker.state.value is SessionNotification.Hidden)

        projects.value = projects.value.copy(lifecycle = ChatPhase.Responding)
        runCurrent()
        assertVisible(R.string.session_running, false, tracker.state.value)

        advanceTimeBy(10.minutes)
        runCurrent()
        assertVisible(R.string.session_running, false, tracker.state.value)

        projects.value = projects.value.copy(lifecycle = null)
        runCurrent()
        assertVisible(R.string.device_control_connected, false, tracker.state.value)

        advanceTimeBy(5.minutes)
        runCurrent()
        assertTrue(tracker.state.value is SessionNotification.Hidden)

        visibility.setVisible(true)
        visibility.setVisible(false)
        runCurrent()
        assertVisible(R.string.device_control_connected, false, tracker.state.value)
    }

    @Test
    fun prioritizesDeviceControlAndUpdatesWorkingTextWithoutRestarting() = runTest {
        val projects = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.Ready(), lifecycle = ChatPhase.Starting))
        val providers = MutableStateFlow<ProviderState>(Readiness.Loading)
        val device = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val adb = MutableStateFlow(AdbSetupState())
        val visibility = AppVisibility(mockDispatchers()).apply { setVisible(true) }
        val tracker = tracker(projects, providers, device, adb, visibility)

        backgroundScope.launch { tracker.track() }
        runCurrent()
        assertTrue(tracker.state.value is SessionNotification.Hidden)

        visibility.setVisible(false)
        runCurrent()
        assertVisible(R.string.session_starting, false, tracker.state.value)

        projects.value = projects.value.copy(lifecycle = ChatPhase.Finishing)
        runCurrent()
        assertVisible(R.string.session_running, false, tracker.state.value)

        device.value = Readiness.Ready(DeviceControlState(active = true))
        runCurrent()
        assertVisible(R.string.device_control_active, true, tracker.state.value)

        device.value = Readiness.NotSetUp
        projects.value = projects.value.copy(lifecycle = null)
        runCurrent()
        assertVisible(R.string.session_loading_providers, false, tracker.state.value)

        providers.value = Readiness.Partial(ProviderSetupState(working = true))
        runCurrent()
        assertVisible(R.string.session_updating_providers, false, tracker.state.value)

        providers.value = Readiness.Ready(ProviderSessionState(ProviderCatalog(), AvailableModel("p", "m", "M"), working = false))
        runCurrent()
        assertVisible(R.string.session_idle, false, tracker.state.value)
    }

    private fun assertVisible(textResource: Int, deviceActive: Boolean, actual: SessionNotification) {
        assertTrue(actual is SessionNotification.Visible)
        val visible = actual as SessionNotification.Visible
        assertEquals(textResource, visible.textResource)
        assertEquals(deviceActive, visible.deviceActive)
    }

    private fun tracker(
        projects: MutableStateFlow<ProjectChatsState>,
        providers: MutableStateFlow<ProviderState>,
        device: MutableStateFlow<DeviceState>,
        adb: MutableStateFlow<AdbSetupState>,
        visibility: AppVisibility,
    ) = SessionNotificationTracker(
        session = mockk<ProjectChats> { every { state } returns projects },
        providerSessions = mockk<ProviderModelsClient> { every { state } returns providers },
        deviceControl = mockk<AndroidDeviceControl> { every { state } returns device },
        adbSetup = mockk<AndroidAdbSetup> { every { state } returns adb },
        visibility = visibility,
    mockDispatchers(),
    )
}
