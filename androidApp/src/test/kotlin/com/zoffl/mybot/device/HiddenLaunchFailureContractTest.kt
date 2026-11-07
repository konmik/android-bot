package com.zoffl.mybot.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.stateful.settings.CredentialKind
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import io.mockk.mockk
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies

class HiddenLaunchFailureContractTest {
    @Test
    fun disconnectedLaunchRetainsItsFailureUntilTheOwnerClearsTheTarget() = runTest {
        for (policy in DisplayPolicy.entries) {
            val policies = DeviceOwnerPolicies()
            val owner = policies.register(policy)
            val connection = AdbConnection(mockk(), AdbInputLeases(), StandardTestDispatcher(testScheduler))
            val apps = HiddenApps(connection, policies)
            val failure = apps.launch(owner, buildJsonObject {}).assertFailure()
            assertEquals("adb_disconnected", failure.code)
            assertEquals(failure, apps.checkAvailable(owner).assertFailure())
            apps.clear(owner)
            when (policy) {
                DisplayPolicy.VirtualOnly -> assertEquals("hidden_target_required", apps.checkAvailable(owner).assertFailure().code)
                DisplayPolicy.PhysicalAllowed -> assertEquals(Result.Success(Unit), apps.checkAvailable(owner))
            }
        }
    }
    @Test
    fun failedVisibleLaunchAndDisconnectKeepTheTargetFailureUntilRelease() = runTest {
        for (policy in DisplayPolicy.entries) {
            val policies = DeviceOwnerPolicies()
            val owner = policies.register(policy)
            val connection = AdbConnection(mockk(), AdbInputLeases(), StandardTestDispatcher(testScheduler))
            val apps = HiddenApps(connection, policies)
            val failure = apps.launch(owner, buildJsonObject {}).assertFailure()
            assertEquals("adb_disconnected", apps.launchVisible(owner, buildJsonObject {}).assertFailure().code)
            assertEquals(failure, apps.checkAvailable(owner).assertFailure())
            connection.disconnectTransport(false)
            assertEquals(failure, apps.checkAvailable(owner).assertFailure())
            apps.release(owner)
            when (policy) {
                DisplayPolicy.VirtualOnly -> assertEquals("hidden_target_required", apps.checkAvailable(owner).assertFailure().code)
                DisplayPolicy.PhysicalAllowed -> apps.checkAvailable(owner).assertSuccess()
            }
        }
    }

    @Test
    fun revokedOwnersCannotRequestUnlockOrOtherNativeCommands() = runTest {
        val policies = DeviceOwnerPolicies()
        val owner = policies.register(DisplayPolicy.PhysicalAllowed)
        val connection = AdbConnection(mockk(), AdbInputLeases(), StandardTestDispatcher(testScheduler))
        val apps = HiddenApps(connection, policies)
        policies.remove(owner)
        assertEquals("invalid_owner", apps.checkAvailable(owner).assertFailure().code)
        assertEquals("invalid_owner", apps.command(owner, "screenshot").assertFailure().code)
        assertEquals("invalid_owner", apps.unlockScreen(owner, CredentialKind.None, charArrayOf()).assertFailure().code)
    }
}
