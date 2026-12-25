package com.zoffl.android.bot.ui.adb

import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.fixtureAdb
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.gateway.device.AdbPairingLauncher
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.ui.settings.adbsetup.AdbPairingFeedback
import com.zoffl.android.bot.ui.settings.adbsetup.AdbPairingPermission
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupNoticeKind
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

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
        assertIs<AdbSetupConnection.DisableTimeoutRequired>(model.state.value.connection)
        runCurrent()
        timeout.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertIs<AdbSetupConnection.Connected>(model.state.value.connection)
        timeout.value = AdbAuthorizationTimeoutState()
        runCurrent()
        assertIs<AdbSetupConnection.DisableTimeoutRequired>(model.state.value.connection)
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
        assertEquals(AdbPairingPermission.LocalNetwork, initial.missingPermission)
        assertEquals(AdbPairingFeedback.InProgress, model.state.value.pairingFeedback)
        assertEquals(AdbPairingPermission.LocalNetwork, model.requestPairing())
        service.value = Readiness.Ready(DeviceControlState(connected = true))
        runCurrent()
        assertIs<AdbSetupConnection.Connected>(model.state.value.connection)
        assertNull(model.requestPairing())
        service.value = Readiness.NotSetUp
        runCurrent()
        assertEquals(AdbPairingPermission.LocalNetwork, model.requestPairing())
        permissionsState.value = AppPermissionState(emptyList())
        runCurrent()
        val ready = assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection)
        assertNull(ready.missingPermission)
        assertEquals(AdbPairingFeedback.InProgress, model.state.value.pairingFeedback)
        assertNull(model.requestPairing())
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
        assertEquals(AdbPairingPermission.LocalNetwork, model.requestPairing())
        val blocked = assertIs<AdbSetupConnection.NotConnected>(model.state.value.connection)
        assertFalse(blocked.waiting)
        verify(exactly = 0) { launcher.start() }
        permissionsState.value = AppPermissionState(emptyList())
        runCurrent()
        assertNull(model.requestPairing())
        verify(exactly = 1) { launcher.start() }
    }

    @Test
    fun connectingDuringPermissionRefreshCancelsPairingLaunch() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val service = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val permissionsState = MutableStateFlow(AppPermissionState(emptyList()))
        val permissions = mockPermissions(permissionsState)
        coEvery { permissions.refresh() } coAnswers { gate.await() }
        val launcher = mockk<AdbPairingLauncher>(relaxed = true)
        val model = fixtureAdb(
            service,
            MutableStateFlow(AdbSetupState()),
            MutableStateFlow<PairingStatus>(PairingStatus.Ready()),
            permissions = permissions,
            pairingLauncher = launcher,
        )
        val request = async { model.requestPairing() }
        runCurrent()
        service.value = Readiness.Ready(DeviceControlState(connected = true))
        runCurrent()
        assertTrue(request.isCancelled)
        verify(exactly = 0) { launcher.start() }
    }
}
