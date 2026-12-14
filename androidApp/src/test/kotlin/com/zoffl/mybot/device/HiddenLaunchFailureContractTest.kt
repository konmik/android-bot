package com.zoffl.mybot.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import io.mockk.mockk

class HiddenLaunchFailureContractTest {
    @Test
    fun disconnectedLaunchRetainsItsFailureUntilTheOwnerClearsTheTarget() = runTest {
        for (policy in DisplayPolicy.entries) {
            val owner = "owner"
            val transport = AdbTransport(mockk(), StandardTestDispatcher(testScheduler))
            val apps = HiddenApps(transport)
            val failure = apps.launch(owner, policy, buildJsonObject {}).assertFailure()
            assertEquals("adb_disconnected", failure.code)
            assertEquals(failure, apps.checkAvailable(owner, policy).assertFailure())
            apps.clear(owner)
            when (policy) {
                DisplayPolicy.VirtualOnly -> assertEquals("hidden_target_required", apps.checkAvailable(owner, policy).assertFailure().code)
                DisplayPolicy.PhysicalAllowed -> assertEquals(Result.Success(Unit), apps.checkAvailable(owner, policy))
            }
        }
    }
    @Test
    fun failedVisibleLaunchAndDisconnectKeepTheTargetFailureUntilRelease() = runTest {
        for (policy in DisplayPolicy.entries) {
            val owner = "owner"
            val transport = AdbTransport(mockk(), StandardTestDispatcher(testScheduler))
            val apps = HiddenApps(transport)
            val failure = apps.launch(owner, policy, buildJsonObject {}).assertFailure()
            assertEquals("adb_disconnected", apps.launchVisible(owner, policy, buildJsonObject {}).assertFailure().code)
            assertEquals(failure, apps.checkAvailable(owner, policy).assertFailure())
            transport.disconnect()
            assertEquals(failure, apps.checkAvailable(owner, policy).assertFailure())
            apps.release(owner)
            when (policy) {
                DisplayPolicy.VirtualOnly -> assertEquals("hidden_target_required", apps.checkAvailable(owner, policy).assertFailure().code)
                DisplayPolicy.PhysicalAllowed -> apps.checkAvailable(owner, policy).assertSuccess()
            }
        }
    }
}
