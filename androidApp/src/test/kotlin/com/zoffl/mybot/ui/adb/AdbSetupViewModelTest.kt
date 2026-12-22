package com.zoffl.mybot.ui.adb

import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.fixtureAdb
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingPermission
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupUiState
import kotlin.test.assertIs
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
import com.zoffl.mybot.ui.settings.adbsetup.kind
import com.zoffl.mybot.ui.settings.adbsetup.statusRes
import com.zoffl.mybot.ui.settings.adbsetup.timeoutDisabled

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
        assertIs<AdbSetupUiState.TimeoutRequired>(model.state.value)
        runCurrent()
        timeout.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertIs<AdbSetupUiState.Connected>(model.state.value)
        timeout.value = AdbAuthorizationTimeoutState()
        runCurrent()
        assertIs<AdbSetupUiState.TimeoutRequired>(model.state.value)
    }

    @Test
    fun permissionFailuresRemainVisibleAfterRecreationUntilPairingStarts() = runTest(dispatcher) {
        val service = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val enabled = MutableStateFlow(AdbSetupState(enabled = true))
        val pairing = MutableStateFlow<PairingStatus>(PairingStatus.Ready(R.string.adb_pairing_status_connecting, kind = AdbSetupStatusKind.Progress))
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.LocalNetwork)))
        val permissions = mockPermissions(permissionsState)
        val launcher = mockk<AdbPairingLauncher>(relaxed = true)
        val first = fixtureAdb(service, enabled, pairing, permissions = permissions, pairingLauncher = launcher)
        assertEquals(AdbPairingPermission.LocalNetwork, first.requestPairing().assertFailure())
        runCurrent()
        val restored = fixtureAdb(service, enabled, pairing, permissions = permissions, pairingLauncher = launcher)
        val blocked = assertIs<AdbSetupUiState.Waiting>(restored.state.value)
        assertEquals(R.string.adb_setup_permission_local_network, blocked.missingPermission?.messageRes)
        permissionsState.value = AppPermissionState(emptyList())
        restored.requestPairing().assertSuccess()
        runCurrent()
        val ready = assertIs<AdbSetupUiState.Waiting>(restored.state.value)
        assertEquals(null, ready.missingPermission)
        assertEquals(R.string.adb_pairing_status_connecting, ready.statusRes)
    }

    @Test
    fun observesConnectionAndPairingStatusWithoutScreenParameters() = runTest(dispatcher) {
        val service = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val enabled = MutableStateFlow(AdbSetupState())
        val pairing = MutableStateFlow<PairingStatus>(PairingStatus.Ready(R.string.adb_pairing_status_checking, showOnScreen = false))
        val model = fixtureAdb(service, enabled, pairing)
        assertIs<AdbSetupUiState.Connected>(model.state.value)
        assertEquals(null, model.state.value.statusRes)
        runCurrent()
        service.value = Readiness.NotSetUp
        enabled.value = AdbSetupState(enabled = true)
        pairing.value = PairingStatus.Ready(R.string.adb_pairing_status_enter_code, kind = AdbSetupStatusKind.Error)
        runCurrent()
        assertIs<AdbSetupUiState.Waiting>(model.state.value)
        assertEquals(R.string.adb_pairing_status_enter_code, model.state.value.statusRes)
        assertEquals(AdbSetupStatusKind.Error, model.state.value.kind)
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
        assertEquals(AdbPairingPermission.LocalNetwork, model.requestPairing().assertFailure())
        verify(exactly = 0) { launcher.start() }
        permissionsState.value = AppPermissionState(emptyList())
        model.requestPairing().assertSuccess()
        verify(exactly = 1) { launcher.start() }
    }
}
