package com.zoffl.mybot.settings

import com.zoffl.mybot.testDeviceControl
import android.app.Application
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.assertFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.test.assertIs
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProviderConnectionFailureTest {
    @Test
    fun factoryCancellationReleasesTheOwnerAndPreservesCancellation() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val cancellation = FactoryCancellation("factory cancelled")
        var owner = ""
        val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = deviceControl, ioDispatcher = ioDispatcher) { _, registered, _ ->
            owner = registered
            throw cancellation
        }
        try {
            val observed = try {
                client.load().assertFailure()
                null
            } catch (error: CancellationException) { error }
            assertSame(cancellation, observed)
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
            assertEquals(Readiness.Loading, client.state.value)
        } finally { client.close() }
    }

    @Test
    fun factoryFailureReleasesEveryAttemptedOwner() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val owners = mutableListOf<String>()
        val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = deviceControl, ioDispatcher = ioDispatcher) { _, owner, _ ->
            owners.add(owner)
            Result.Failure("unavailable")
        }
        try {
            repeat(2) { assertEquals("unavailable", client.load().assertFailure()) }
            assertEquals(2, owners.size)
            assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
            assertEquals("unavailable", assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state.error)
            owners.forEach { assertEquals("invalid_owner", deviceControl.displayPolicy(it).assertFailure().code) }
            assertFalse(assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state.working)
        } finally { client.close() }
    }

    private class FactoryCancellation(val origin: String) : CancellationException(origin)
}
