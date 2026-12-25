package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddenLaunchFailureContractTest {
    @Test
    fun disconnectedLaunchRetainsItsFailureUntilTheOwnerClearsTheTarget() = runTest {
        for (policy in DisplayPolicy.entries) {
            val owner = "owner"
            val dispatcher = StandardTestDispatcher(testScheduler)
            val transport = AdbTransport(mockk(), mockk(), mockDispatchers(dispatcher))
            val apps = HiddenApps(transport, mockDispatchers(dispatcher))
            val failure = apps.launch(owner, policy, IntentLaunchSpec()).assertFailure()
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
            val dispatcher = StandardTestDispatcher(testScheduler)
            val transport = AdbTransport(mockk(), mockk(), mockDispatchers(dispatcher))
            val apps = HiddenApps(transport, mockDispatchers(dispatcher))
            val failure = apps.launch(owner, policy, IntentLaunchSpec()).assertFailure()
            assertEquals("adb_disconnected", apps.launchVisible(owner, policy, IntentLaunchSpec()).assertFailure().code)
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
