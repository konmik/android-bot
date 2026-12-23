package com.zoffl.mybot.ui.adb

import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.fixtureAdb
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingFeedback
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingPermission
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingRequest
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupNoticeKind
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import io.mockk.coEvery
import io.mockk.coVerify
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
        val model = fixtureAdb(service, MutableStateFlow(AdbSetupState()), MutableStateFlow<PairingStatus>(PairingStatus.Ready()), timeout)
        assertIs<AdbSetupConnection.TimeoutRequired>(model.state.value.connection)
        runCurrent()
        timeout.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertIs<AdbSetupConnection.Connected>(model.state.value.connection)
        timeout.value = AdbAuthorizationTimeoutState()
        runCurrent()
        assertIs<AdbSetupConnection.TimeoutRequired>(model.state.value.connection)
    }

    @Test
    fun permissionFailuresStayVisibleUntilAccessIsGrantedAndNeverResurrectAfterConnection() = runTest(dispatcher) {
        val service = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val enabled = MutableStateFlow(AdbSetupState(enabled = true))
        val pairing = MutableStateFlow<PairingStatus>(PairingStatus.Ready(R.string.adb_pairing_status_connecting, kind = AdbSetupStatusKind.Progress))
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.LocalNetwork)))
        val permissions = mockPermissions(permissionsState)
        val launcher = mockk<AdbPairingLauncher>(relaxed = true)
        val model = fixtureAdb(service, enabled, pairing, permissions = permissions, pairingLauncher = launcher)
        val initial = assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection)
        assertTrue(initial.waiting)
        assertEquals(AdbPairingRequest.Idle, initial.pairingRequest)
        assertEquals(AdbPairingFeedback.InProgress, model.state.value.pairingFeedback)
        model.requestPairing()
        runCurrent()
        val blocked = assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection)
        assertTrue(blocked.waiting)
        assertEquals(AdbPairingRequest.Blocked(AdbPairingPermission.LocalNetwork), blocked.pairingRequest)
        assertEquals(AdbPairingFeedback.InProgress, model.state.value.pairingFeedback)
        service.value = Readiness.Ready(DeviceControlState(connected = true))
        runCurrent()
        assertIs<AdbSetupConnection.Connected>(model.state.value.connection)
        service.value = Readiness.NotSetUp
        runCurrent()
        assertEquals(AdbPairingRequest.Idle, assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest)
        model.requestPairing()
        runCurrent()
        assertEquals(
            AdbPairingRequest.Blocked(AdbPairingPermission.LocalNetwork),
            assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest,
        )
        permissionsState.value = AppPermissionState(emptyList())
        runCurrent()
        val ready = assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection)
        assertEquals(AdbPairingRequest.Idle, ready.pairingRequest)
        assertEquals(AdbPairingFeedback.InProgress, model.state.value.pairingFeedback)
        model.requestPairing()
        runCurrent()
        verify(exactly = 1) { launcher.start() }
    }

    @Test
    fun observesConnectionAndPairingStatusWithoutScreenParameters() = runTest(dispatcher) {
        val service = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val enabled = MutableStateFlow(AdbSetupState())
        val pairing = MutableStateFlow<PairingStatus>(PairingStatus.Ready(R.string.adb_pairing_status_checking, showOnScreen = false))
        val model = fixtureAdb(service, enabled, pairing)
        assertIs<AdbSetupConnection.Connected>(model.state.value.connection)
        assertEquals(AdbPairingFeedback.None, model.state.value.pairingFeedback)
        runCurrent()
        service.value = Readiness.NotSetUp
        enabled.value = AdbSetupState(enabled = true)
        pairing.value = PairingStatus.Ready(R.string.adb_pairing_status_enter_code, kind = AdbSetupStatusKind.Error)
        runCurrent()
        val waiting = assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection)
        assertTrue(waiting.waiting)
        assertEquals(AdbPairingFeedback.Notice(R.string.adb_pairing_status_enter_code, AdbSetupNoticeKind.Error), model.state.value.pairingFeedback)
    }

    @Test
    fun missingPermissionsBlockPairingUntilTheUserRetriesWithAccess() = runTest(dispatcher) {
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.LocalNetwork)))
        val launcher = mockk<AdbPairingLauncher>(relaxed = true)
        val model = fixtureAdb(
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(AdbSetupState()),
            MutableStateFlow<PairingStatus>(PairingStatus.Ready()),
            permissions = mockPermissions(permissionsState),
            pairingLauncher = launcher,
        )
        model.requestPairing()
        runCurrent()
        val blocked = assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection)
        assertFalse(blocked.waiting)
        assertEquals(AdbPairingRequest.Blocked(AdbPairingPermission.LocalNetwork), blocked.pairingRequest)
        verify(exactly = 0) { launcher.start() }
        permissionsState.value = AppPermissionState(emptyList())
        model.requestPairing()
        runCurrent()
        assertEquals(AdbPairingRequest.Idle, assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest)
        verify(exactly = 1) { launcher.start() }
    }

    @Test
    fun concurrentPairingRequestsAreIgnoredWhileRefreshingPermissions() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val permissionsState = MutableStateFlow(AppPermissionState(emptyList()))
        val permissions = mockPermissions(permissionsState)
        coEvery { permissions.refresh() } coAnswers { gate.await() }
        val launcher = mockk<AdbPairingLauncher>(relaxed = true)
        val model = fixtureAdb(
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(AdbSetupState()),
            MutableStateFlow<PairingStatus>(PairingStatus.Ready()),
            permissions = permissions,
            pairingLauncher = launcher,
        )
        model.requestPairing()
        runCurrent()
        assertEquals(AdbPairingRequest.Requesting, assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest)
        model.requestPairing()
        runCurrent()
        coVerify(exactly = 1) { permissions.refresh() }
        gate.complete(Unit)
        runCurrent()
        assertEquals(AdbPairingRequest.Idle, assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection).pairingRequest)
        verify(exactly = 1) { launcher.start() }
    }
}
