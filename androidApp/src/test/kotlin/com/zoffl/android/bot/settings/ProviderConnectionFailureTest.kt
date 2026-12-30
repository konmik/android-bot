package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers



import android.app.Application
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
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
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                throw cancellation
            }
        }
        val client = ProviderTestClient(
            { Result.Success(ProviderContext()) },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = ProviderHostGateway(agentHost, mockDispatchers(ioDispatcher)),
        )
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
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                owners.add(thirdArg())
                Result.Failure("unavailable")
            }
        }
        val client = ProviderTestClient(
            { Result.Success(ProviderContext()) },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = ProviderHostGateway(agentHost, mockDispatchers(ioDispatcher)),
        )
        try {
            repeat(2) { assertEquals("unavailable", client.load().assertFailure()) }
            assertEquals(2, owners.size)
            val failed = assertIs<ProviderSetupState.Failed>(assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state)
            assertEquals(UiText.Literal("unavailable"), failed.error)
            owners.forEach { assertEquals("invalid_owner", deviceControl.displayPolicy(it).assertFailure().code) }
            assertFalse(failed.working)
        } finally { client.close() }
    }

    @Test
    fun closingDuringAcquisitionClosesTheLateConnectionAndReleasesItsOwner() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val release = CompletableDeferred<Unit>()
        var owner = ""
        var closures = 0
        val worker = HostSessionKey(1L)
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                withContext(NonCancellable) { release.await() }
                Result.Success(worker)
            }
            every { events(worker) } returns flow { }
            every { closeSession(worker) } answers { closures++; Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val client = ProviderTestClient(
            { Result.Success(ProviderContext()) },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = ProviderHostGateway(agentHost, mockDispatchers(ioDispatcher)),
        )
        val waiting = backgroundScope.async { client.load() }
        runCurrent()
        assertTrue(owner.isNotEmpty())
        val closing = backgroundScope.async { client.close() }
        runCurrent()
        client.state.first { it == Readiness.NotSetUp }
        assertEquals(Readiness.NotSetUp, client.state.value)
        release.complete(Unit)
        runCurrent()
        closing.await()
        assertEquals("Provider settings are closed.", waiting.await().assertFailure())
        assertEquals(1, closures)
        assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
        client.close()
        assertEquals(1, closures)
    }

    @Test
    fun cancellingAcquisitionReleasesTheLateConnectionAndAllowsAnotherRequest() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = testDeviceControl(ioDispatcher)
        val release = CompletableDeferred<Unit>()
        var owner = ""
        var attempts = 0
        var closures = 0
        val worker = HostSessionKey(1L)
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                attempts++
                owner = thirdArg()
                if (attempts == 1) {
                    withContext(NonCancellable) { release.await() }
                    Result.Success(worker)
                } else Result.Failure("retry")
            }
            every { closeSession(worker) } answers { closures++; Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val client = ProviderTestClient(
            { Result.Success(ProviderContext()) },
            deviceControl = deviceControl,
            ioDispatcher = ioDispatcher,
            host = ProviderHostGateway(agentHost, mockDispatchers(ioDispatcher)),
        )
        try {
            val waiting = backgroundScope.async { client.refresh() }
            runCurrent()
            val firstOwner = owner
            waiting.cancel()
            release.complete(Unit)
            runCurrent()
            assertTrue(waiting.isCancelled)
            assertEquals(1, closures)
            assertEquals("invalid_owner", deviceControl.displayPolicy(firstOwner).assertFailure().code)
            assertEquals("retry", client.refresh().assertFailure())
            assertEquals(2, attempts)
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
        } finally { client.close() }
    }

    private class FactoryCancellation(val origin: String) : CancellationException(origin)
}
