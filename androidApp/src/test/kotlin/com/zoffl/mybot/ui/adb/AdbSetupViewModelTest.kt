package com.zoffl.mybot.ui.adb

import com.zoffl.mybot.stateful.device.AdbSetupState

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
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
    fun permissionFailuresRemainVisibleAfterRecreationUntilPairingStarts() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val service = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val enabled = MutableStateFlow(AdbSetupState(enabled = true))
        val pairing = MutableStateFlow(PairingStatus("Connecting", kind = AdbSetupStatusKind.Progress))
        val first = AdbSetupViewModel(saved, service, enabled, pairing)
        assertFalse(first.permissionsResult(false))
        val restored = AdbSetupViewModel(saved, service, enabled, pairing)
        val blocked = restored.state.value
        assertEquals(AdbSetupConnection.Waiting, blocked.connection)
        assertEquals("Allow notifications and local network access to pair this phone.", blocked.status)
        assertEquals(AdbSetupStatusKind.Error, blocked.kind)
        assertTrue(restored.startPairing(true))
        runCurrent()
        assertEquals("Connecting", restored.state.value.status)
    }

    @Test
    fun observesConnectionAndPairingStatusWithoutScreenParameters() = runTest(dispatcher) {
        val service = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val enabled = MutableStateFlow(AdbSetupState())
        val pairing = MutableStateFlow(PairingStatus("Background notice", showOnScreen = false))
        val model = AdbSetupViewModel(SavedStateHandle(), service, enabled, pairing)
        assertEquals(emptyList<String>(), model.requiredPermissions(true, true))
        assertEquals(listOf("android.permission.ACCESS_LOCAL_NETWORK"), model.requiredPermissions(true, false))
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
    fun requestsMissingPermissionsBeforeStartingPairing() = runTest(dispatcher) {
        val model = AdbSetupViewModel(SavedStateHandle(), MutableStateFlow<DeviceState>(Readiness.NotSetUp), MutableStateFlow(AdbSetupState()), MutableStateFlow(PairingStatus("")))
        var missing = listOf("android.permission.ACCESS_LOCAL_NETWORK")
        var requested = emptyList<String>()
        var starts = 0
        model.bind(AdbSetupActions({ missing }, { requested = it }, { true }, { starts++ }))
        model.requestPairing()
        assertEquals(missing, requested)
        assertEquals(0, starts)
        model.permissionsReturned(false)
        assertEquals(0, starts)
        missing = emptyList()
        model.permissionsReturned(true)
        assertEquals(1, starts)
        model.requestPairing()
        assertEquals(2, starts)
    }
}
