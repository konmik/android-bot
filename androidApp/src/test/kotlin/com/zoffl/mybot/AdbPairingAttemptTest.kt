package com.zoffl.mybot

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.gateway.device.AdbDiscovery
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.PairingLifecycle
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingAttemptTest {
    @Test
    fun aBufferedOlderSetupGenerationDoesNotFinishARestartedSession() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow(AdbConnectionState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, StandardTestDispatcher(testScheduler))
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { pairing.observeSession() }
        launch {
            setupState.value = setupState.value.copy(setupGeneration = 1)
            pairing.start()
        }
        runCurrent()
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Waiting)
        assertEquals(1L, pairing.state.value.setupGeneration)
    }

    @Test
    fun restartingAdoptsTheCurrentSetupGenerationBeforeQueuedChangesAreObserved() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow(AdbConnectionState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, StandardTestDispatcher(testScheduler))
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { pairing.observeSession() }
        runCurrent()
        pairing.start()
        setupState.value = setupState.value.copy(setupGeneration = 1)
        pairing.start()
        val restarted = pairing.state.value
        runCurrent()
        assertEquals(restarted, pairing.state.value)
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Waiting)
    }

    @Test
    fun aTimedOutSessionRejectsLateReplies() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } returns Result.Success(Unit)
        }
        val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
        pairing.start()
        val token = (pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken
        launch { pairing.expireWaitingSession(token) }
        advanceUntilIdle()
        val expired = pairing.state.value
        pairing.pairAndConnect(token, "123456")
        pairing.cancel(token)
        assertEquals(expired, pairing.state.value)
        coVerify(exactly = 0) { setup.discoverEndpoint(any()) }
        coVerify(exactly = 0) { setup.disconnect() }
    }

    @Test
    fun cancellingWaitsForDisconnectCleanupBeforeFinishing() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow(AdbConnectionState())
        val disconnecting = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { disconnect() } coAnswers {
                setupState.value = setupState.value.copy(setupGeneration = 1)
                disconnecting.complete(Unit)
                cleaned.await()
                Result.Success(Unit)
            }
        }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, StandardTestDispatcher(testScheduler))
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { pairing.observeSession() }
        runCurrent()
        pairing.start()
        val operation = launch { pairing.cancel((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken) }
        disconnecting.await()
        runCurrent()
        assertFalse(pairing.state.value.lifecycle is PairingLifecycle.Finished)
        cleaned.complete(Unit)
        operation.join()
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Finished)
    }

    @Test
    fun runResetsStateAndObservesDependenciesUntilItsCallerIsCancelled() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow(AdbConnectionState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, StandardTestDispatcher(testScheduler))
        val first = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { pairing.observeSession() }
        runCurrent()
        connectionState.value = connectionState.value.copy(connected = true)
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Finished)
        first.cancelAndJoin()

        connectionState.value = connectionState.value.copy(connected = false)
        val second = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { pairing.observeSession() }
        runCurrent()
        assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        assertFalse(pairing.state.value.lifecycle is PairingLifecycle.Finished)
        setupState.value = setupState.value.copy(setupGeneration = 1)
        runCurrent()
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Finished)
        second.cancelAndJoin()

        pairing.start()
        val stopped = pairing.state.value
        connectionState.value = connectionState.value.copy(connected = true)
        setupState.value = setupState.value.copy(setupGeneration = 2)
        runCurrent()
        assertEquals(stopped, pairing.state.value)
    }

    @Test
    fun replyReturnsOnlyAfterTheConnectionCompletes() = runTest {
        val connecting = CompletableDeferred<Unit>()
        val connected = CompletableDeferred<Unit>()
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
            coEvery { pair(12345, "123456") } returns Result.Success(Unit)
            coEvery { connect(12345) } coAnswers {
                connecting.complete(Unit)
                connected.await()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
        pairing.start()
        var returned = false
        val operation = launch {
            pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456")
            returned = true
        }
        connecting.await()
        assertFalse(returned)
        assertEquals(AdbSetupStatusKind.Progress, pairing.state.value.kind)
        connected.complete(Unit)
        operation.join()
        assertTrue(returned)
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Finished)
    }

    @Test
    fun cancellingTheCallerCancelsPairingAndConnectionWork() = runTest {
        for (stage in listOf("pair", "connect")) {
            val entered = CompletableDeferred<Unit>()
            var cancelled = false
            suspend fun waitForCancellation(): Result<Unit, String> {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled = true }
            }
            val setupState = MutableStateFlow(AdbSetupState())
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
                coEvery { pair(12345, "123456") } coAnswers {
                    if (stage == "pair") waitForCancellation() else Result.Success(Unit)
                }
                coEvery { connect(12345) } coAnswers { waitForCancellation() }
            }
            val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
            pairing.start()
            val operation = launch { pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456") }
            entered.await()
            operation.cancelAndJoin()
            assertTrue(cancelled)
            assertTrue(operation.isCancelled)
            assertEquals("Pairing cancelled.", pairing.state.value.message)
            assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        }
    }

    @Test
    fun rejectedSixDigitCodeFailsBeforeConnectingAndCanBeRetried() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
            coEvery { pair(12345, "000000") } returnsMany listOf(Result.Failure("Wrong code"), Result.Success(Unit))
            coEvery { connect(12345) } returns Result.Success(Unit)
        }
        val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
        pairing.start()
        pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "000000")
        assertEquals("Pairing failed. The code may be wrong or expired. Open a new pairing code and try again.", pairing.state.value.message)
        coVerify(exactly = 0) { setup.connect(any()) }
        pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "000000")
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
    }

    @Test
    fun unavailablePairingEndpointHasABoundedActionableFailure() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } coAnswers { awaitCancellation() }
        }
        val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
        pairing.start()
        pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456")
        assertEquals(30_000L, testScheduler.currentTime)
        assertEquals("Pairing timed out. Keep the pairing code dialog open and enter its current code again.", pairing.state.value.message)
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Waiting)
    }

    @Test
    fun connectionFailureAfterPairingShowsAConnectionError() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } returns Result.Failure("Connection refused")
        }
        val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
        pairing.start()
        pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456")
        assertEquals("Paired, but connection failed. Check Wireless debugging is on, then start pairing again.", pairing.state.value.message)
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Waiting)
    }

    @Test
    fun unavailableConnectionAfterPairingHasABoundedFailure() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } coAnswers { awaitCancellation() }
        }
        val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
        pairing.start()
        pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456")
        assertEquals(45_000L, testScheduler.currentTime)
        assertEquals("Paired, but connection timed out. Check Wireless debugging is on, then start pairing again.", pairing.state.value.message)
        assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Waiting)
    }

    @Test
    fun operationTimeoutsRemainRetryableWhileTheCallerIsActive() = runTest {
        for (stage in listOf("pair", "connect")) {
            val setupState = MutableStateFlow(AdbSetupState())
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair") withTimeout(1000) { awaitCancellation() } else Result.Success(Unit)
                }
                coEvery { connect(any()) } coAnswers { withTimeout(1000) { awaitCancellation() } }
            }
            val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
            pairing.start()
            pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456")
            val expected = if (stage == "pair") "Pairing timed out. Keep the pairing code dialog open and enter its current code again."
            else "Paired, but connection timed out. Check Wireless debugging is on, then start pairing again."
            assertEquals(expected, pairing.state.value.message)
            assertEquals(AdbSetupStatusKind.Error, pairing.state.value.kind)
            assertTrue(pairing.state.value.lifecycle is PairingLifecycle.Waiting)
        }
    }

    @Test
    fun anOwnersTimeoutDoesNotPublishARetryablePairingFailure() = runTest {
        for (stage in listOf("pair", "connect")) {
            val setupState = MutableStateFlow(AdbSetupState())
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair") awaitCancellation() else Result.Success(Unit)
                }
                coEvery { connect(any()) } coAnswers { awaitCancellation() }
            }
            val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
            pairing.start()
            val result = withTimeoutOrNull(1000) {
                pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456")
            }
            assertNull(result)
            assertEquals("Pairing cancelled.", pairing.state.value.message)
            assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        }
    }

    @Test
    fun replacingAnAttemptRejectsItsLateResults() = runTest {
        for (stage in listOf("pair", "connect")) {
            val entered = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val setupState = MutableStateFlow(AdbSetupState())
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair") {
                        entered.complete(Unit)
                        released.await()
                    }
                    Result.Success(Unit)
                }
                coEvery { connect(any()) } coAnswers {
                    entered.complete(Unit)
                    released.await()
                    Result.Success(Unit)
                }
            }
            val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
            pairing.start()
            val old = launch { pairing.pairAndConnect((pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken, "123456") }
            entered.await()
            pairing.start()
            val restarted = pairing.state.value
            released.complete(Unit)
            old.join()
            assertEquals(restarted, pairing.state.value)
            if (stage == "pair") coVerify(exactly = 0) { setup.connect(any()) }
        }
    }

    @Test
    fun aReplyTokenStartsOnlyOneAttempt() = runTest {
        val entered = CompletableDeferred<Unit>()
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
            coEvery { pair(any(), any()) } coAnswers {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
        pairing.start()
        val token = (pairing.state.value.lifecycle as PairingLifecycle.Waiting).replyToken
        val first = launch { pairing.pairAndConnect(token, "123456") }
        entered.await()
        pairing.pairAndConnect(token, "123456")
        coVerify(exactly = 1) { setup.pair(any(), any()) }
        first.cancelAndJoin()
    }
}
