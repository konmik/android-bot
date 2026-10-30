package com.zoffl.mybot.settings

import com.zoffl.mybot.testDeviceControl
import android.app.Application
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProviderConnectionFailureTest {
    private val deviceControl = testDeviceControl()

    @Test
    fun factoryCancellationReleasesTheOwnerAndPreservesCancellation() = runBlocking {
        val cancellation = FactoryCancellation("factory cancelled")
        var owner = ""
        val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = deviceControl) { _, registered, _ ->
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
            assertFalse(client.state.value.working)
        } finally { client.close() }
    }

    @Test
    fun factoryFailureReleasesEveryAttemptedOwner() = runBlocking {
        val owners = mutableListOf<String>()
        val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = deviceControl) { _, owner, _ ->
            owners.add(owner)
            Result.Failure("unavailable")
        }
        try {
            repeat(2) { assertEquals("unavailable", client.load().assertFailure()) }
            assertEquals(2, owners.size)
            owners.forEach { assertEquals("invalid_owner", deviceControl.displayPolicy(it).assertFailure().code) }
            assertFalse(client.state.value.working)
        } finally { client.close() }
    }

    private class FactoryCancellation(val origin: String) : CancellationException(origin)
}
