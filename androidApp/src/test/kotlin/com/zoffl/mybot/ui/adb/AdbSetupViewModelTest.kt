package com.zoffl.mybot.ui.adb

import com.zoffl.mybot.fixtures.fixtureAdb
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import io.mockk.mockk
import io.mockk.verify
import org.junit.Before
import org.junit.Test
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.PairingStatus

@OptIn(ExperimentalCoroutinesApi::class)
class AdbSetupViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aConnectedDeviceRemainsIncompleteUntilAuthorizationTimeoutIsDisabled() = runTest(dispatcher) {
        val service = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val timeout = MutableStateFlow(AdbAuthorizationTimeoutState())
        val model = fixtureAdb(SavedStateHandle(), service, MutableStateFlow(AdbSetupState()), MutableStateFlow(PairingStatus("")), timeout)
        assertEquals(AdbSetupConnection.TimeoutRequired, model.state.value.connection)
        runCurrent()
        timeout.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertEquals(AdbSetupConnection.Connected, model.state.value.connection)
        timeout.value = AdbAuthorizationTimeoutState()
        runCurrent()
        assertEquals(AdbSetupConnection.TimeoutRequired, model.state.value.connection)
    }

    @Test
    fun permissionFailuresRemainVisibleAfterRecreationUntilPairingStarts() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val service = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val enabled = MutableStateFlow(AdbSetupState(enabled = true))
        val pairing = MutableStateFlow(PairingStatus("Connecting", kind = AdbSetupStatusKind.Progress))
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.LocalNetwork)))
        val permissions = mockPermissions(permissionsState)
        val launcher = mockk<AdbPairingLauncher>(relaxed = true)
        val first = fixtureAdb(saved, service, enabled, pairing, permissions = permissions, pairingLauncher = launcher)
        first.requestPairing()
        runCurrent()
        val restored = fixtureAdb(saved, service, enabled, pairing, permissions = permissions, pairingLauncher = launcher)
        val blocked = restored.state.value
        assertEquals(AdbSetupConnection.Waiting, blocked.connection)
        assertEquals("Allow local network access in Android Settings to pair this phone.", blocked.status)
        assertEquals(AdbSetupStatusKind.Error, blocked.kind)
        permissionsState.value = AppPermissionState(emptyList())
        restored.requestPairing()
        runCurrent()
        assertEquals("Connecting", restored.state.value.status)
    }

    @Test
    fun observesConnectionAndPairingStatusWithoutScreenParameters() = runTest(dispatcher) {
        val service = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val enabled = MutableStateFlow(AdbSetupState())
        val pairing = MutableStateFlow(PairingStatus("Background notice", showOnScreen = false))
        val model = fixtureAdb(SavedStateHandle(), service, enabled, pairing)
        assertEquals(AdbSetupConnection.Connected, model.state.value.connection)
        assertEquals("", model.state.value.status)
        runCurrent()
        service.value = Readiness.NotSetUp
        enabled.value = AdbSetupState(enabled = true)
        pairing.value = PairingStatus("Enter the six-digit pairing code.", kind = AdbSetupStatusKind.Error)
        runCurrent()
        assertEquals(AdbSetupConnection.Waiting, model.state.value.connection)
        assertEquals("Enter the six-digit pairing code.", model.state.value.status)
        assertEquals(AdbSetupStatusKind.Error, model.state.value.kind)
    }

    @Test
    fun missingPermissionsBlockPairingUntilTheUserRetriesWithAccess() = runTest(dispatcher) {
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.LocalNetwork)))
        val launcher = mockk<AdbPairingLauncher>(relaxed = true)
        val model = fixtureAdb(
            SavedStateHandle(),
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(AdbSetupState()),
            MutableStateFlow(PairingStatus("")),
            permissions = mockPermissions(permissionsState),
            pairingLauncher = launcher,
        )
        model.requestPairing()
        verify(exactly = 0) { launcher.start() }
        permissionsState.value = AppPermissionState(emptyList())
        model.requestPairing()
        verify(exactly = 1) { launcher.start() }
    }
}
