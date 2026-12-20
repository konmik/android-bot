package com.zoffl.mybot

import com.zoffl.mybot.fixtures.mockDispatchers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.fixtures.mockAdbAuthorizationTimeout
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.gateway.device.AdbEndpoint
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.util.Result
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.stateful.device.kind
import com.zoffl.mybot.stateful.device.message
import com.zoffl.mybot.stateful.device.replyToken

@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingAttemptTest {
    @Test
    fun losingControlDuringTheFinalTimeoutCheckCannotCompletePairing() = runTest {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val timeout = mockAdbAuthorizationTimeout()
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState())
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } coAnswers {
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(mockAdbConnection(connectionState), setup, timeout, mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        coEvery { timeout.refresh() } coAnswers {
            entered.complete(Unit)
            released.await()
        }
        val attempt = launch { pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456") }
        entered.await()
        connectionState.value = AdbConnectionState.Disconnected()
        released.complete(Unit)
        attempt.join()
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Waiting)
        assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
    }

    @Test
    fun aSuccessfulPairingKeepsWaitingUntilAuthorizationTimeoutIsDisabled() = runTest {
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState())
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } coAnswers {
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(mockAdbConnection(connectionState), setup, mockAdbAuthorizationTimeout(timeoutState), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.DisablingTimeout)
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        coVerify(exactly = 1) { setup.pair(any(), any()) }
        coVerify(exactly = 1) { setup.connect(any()) }
    }

    @Test
    fun aDelayedTimeoutCheckCannotReplaceANewerPairingAttempt() = runTest {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val timeout = mockAdbAuthorizationTimeout()
        coEvery { timeout.refresh() } coAnswers {
            entered.complete(Unit)
            released.await()
        }
        val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()) }
        val pairing = AdbPairing(mockAdbConnection(), setup, timeout, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val first = launch { pairing.start() }
        entered.await()
        coEvery { timeout.refresh() } returns Unit
        pairing.prepareAttempt()
        pairing.start()
        runCurrent()
        val restarted = pairing.state.value
        released.complete(Unit)
        first.join()
        runCurrent()
        assertEquals(restarted, pairing.state.value)
        assertTrue(restarted is PairingStatus.Waiting)
    }

    @Test
    fun cancellingTheInitialTimeoutCheckFinishesTheAttempt() = runTest {
        val timeout = mockAdbAuthorizationTimeout()
        coEvery { timeout.refresh() } coAnswers { awaitCancellation() }
        val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()) }
        val pairing = AdbPairing(mockAdbConnection(), setup, timeout, mockDispatchers(StandardTestDispatcher(testScheduler)))
        val start = launch { pairing.start() }
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.CheckingTimeout)
        start.cancelAndJoin()
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Finished)
    }

    @Test
    fun anExistingConnectionWaitsForTimeoutToBeDisabled() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
        val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(mockAdbConnection(connectionState), setup, mockAdbAuthorizationTimeout(timeoutState), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.DisablingTimeout)
        assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Finished)
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        coVerify(exactly = 0) { setup.pair(any(), any()) }
    }

    @Test
    fun disablingTimeoutBeforeConnectingStillWaitsForTheConnection() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(mockAdbConnection(connectionState), setup, mockAdbAuthorizationTimeout(timeoutState), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        assertTrue(pairing.state.value.message.startsWith("Turn on Disable adb authorization timeout"))
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Waiting)
        assertEquals("Open Wireless debugging and choose Pair device with pairing code.", pairing.state.value.message)
        connectionState.value = AdbConnectionState.Connected()
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
    }

    @Test
    fun losingTheConnectionWhileDisablingTimeoutRestoresThePairingStep() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
        val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(mockAdbConnection(connectionState), setup, mockAdbAuthorizationTimeout(timeoutState), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        connectionState.value = AdbConnectionState.Disconnected()
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Waiting)
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun changingTimeoutCannotReviveAnExpiredOrCancelledSession() = runTest {
        for (cancel in listOf(false, true)) {
            val setupState = MutableStateFlow(AdbSetupState())
            val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
            val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState())
            val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
            val pairing = AdbPairing(mockAdbConnection(connectionState), setup, mockAdbAuthorizationTimeout(timeoutState), mockDispatchers(StandardTestDispatcher(testScheduler)))
            pairing.start()
            runCurrent()
            val token = (pairing.state.value as PairingStatus.DisablingTimeout).replyToken
            if (cancel) pairing.cancel(token) else advanceTimeBy(5.minutes)
            runCurrent()
            val finished = pairing.state.value
            assertTrue(finished is PairingStatus.Finished)
            if (!cancel) assertEquals(AdbSetupStatusKind.Error, finished.kind)
            timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
            runCurrent()
            assertEquals(finished, pairing.state.value)
        }
    }

    @Test
    fun aBufferedOlderSetupGenerationDoesNotFinishARestartedSession() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        launch {
            setupState.value = setupState.value.copy(setupGeneration = 1)
            pairing.start()
        }
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Waiting)
        setupState.value = setupState.value.copy(setupGeneration = 2)
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Finished)
    }

    @Test
    fun restartingAdoptsTheCurrentSetupGenerationBeforeQueuedChangesAreObserved() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        runCurrent()
        pairing.start()
        setupState.value = setupState.value.copy(setupGeneration = 1)
        pairing.prepareAttempt()
        pairing.start()
        runCurrent()
        val restarted = pairing.state.value
        runCurrent()
        assertEquals(restarted, pairing.state.value)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun aTimedOutSessionRejectsLateReplies() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } returns Result.Success(Unit)
        }
        val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        val token = (pairing.state.value as PairingStatus.Waiting).replyToken
        advanceTimeBy(5.minutes)
        runCurrent()
        val expired = pairing.state.value
        pairing.pairAndConnect(token, "123456")
        pairing.cancel(token)
        runCurrent()
        assertEquals(expired, pairing.state.value)
        coVerify(exactly = 0) { setup.discoverEndpoint(any()) }
        coVerify(exactly = 0) { setup.disconnect() }
    }

    @Test
    fun cancellingFinishesWithoutDisconnectingDeviceControl() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()

        pairing.cancel((pairing.state.value as PairingStatus.Waiting).replyToken)
        runCurrent()

        assertTrue(pairing.state.value is PairingStatus.Finished)
        assertEquals("Pairing cancelled.", pairing.state.value.message)
        coVerify(exactly = 0) { setup.disconnect() }
    }

    @Test
    fun startResetsStateAndObservesDependencies() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        connectionState.value = AdbConnectionState.Connected()
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        assertTrue(pairing.state.value is PairingStatus.Finished)

        connectionState.value = AdbConnectionState.Disconnected()
        pairing.start()
        runCurrent()
        assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        assertFalse(pairing.state.value is PairingStatus.Finished)
        setupState.value = setupState.value.copy(setupGeneration = 1)
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Finished)
    }

    @Test
    fun replyReturnsOnlyAfterTheConnectionCompletes() = runTest {
        val connecting = CompletableDeferred<Unit>()
        val connected = CompletableDeferred<Unit>()
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(12345, "123456") } returns Result.Success(Unit)
            coEvery { connect(12345) } coAnswers {
                connecting.complete(Unit)
                connected.await()
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(mockAdbConnection(connectionState), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        var returned = false
        val operation = launch {
            pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
            returned = true
        }
        connecting.await()
        runCurrent()
        assertFalse(returned)
        assertEquals(AdbSetupStatusKind.Progress, pairing.state.value.kind)
        connected.complete(Unit)
        operation.join()
        runCurrent()
        assertTrue(returned)
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        assertTrue(pairing.state.value is PairingStatus.Finished)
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
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
                coEvery { pair(12345, "123456") } coAnswers {
                    if (stage == "pair") waitForCancellation() else Result.Success(Unit)
                }
                coEvery { connect(12345) } coAnswers { waitForCancellation() }
            }
            val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
            pairing.start()
            runCurrent()
            val operation = launch { pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456") }
            entered.await()
            operation.cancelAndJoin()
            runCurrent()
            assertTrue(cancelled)
            assertTrue(operation.isCancelled)
            assertEquals("Pairing cancelled.", pairing.state.value.message)
            assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        }
    }

    @Test
    fun rejectedSixDigitCodeFailsBeforeConnectingAndCanBeRetried() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(12345, "000000") } returnsMany listOf(Result.Failure("Wrong code"), Result.Success(Unit))
            coEvery { connect(12345) } coAnswers {
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(mockAdbConnection(connectionState), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "000000")
        runCurrent()
        assertEquals("Pairing failed. The code may be wrong or expired. Open a new pairing code and try again.", pairing.state.value.message)
        coVerify(exactly = 0) { setup.connect(any()) }
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "000000")
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
    }

    @Test
    fun unavailablePairingEndpointHasABoundedActionableFailure() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } coAnswers { awaitCancellation() }
        }
        val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertEquals(30_000L, testScheduler.currentTime)
        assertEquals("Pairing timed out. Keep the pairing code dialog open and enter its current code again.", pairing.state.value.message)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun connectionFailureAfterPairingShowsAConnectionError() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } returns Result.Failure("Connection refused")
        }
        val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertEquals("Paired, but connection failed. Check Wireless debugging is on, then start pairing again.", pairing.state.value.message)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun unavailableConnectionAfterPairingHasABoundedFailure() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
            coEvery { connect(any()) } coAnswers { awaitCancellation() }
        }
        val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertEquals(45_000L, testScheduler.currentTime)
        assertEquals("Paired, but connection timed out. Check Wireless debugging is on, then start pairing again.", pairing.state.value.message)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun operationTimeoutsRemainRetryableWhileTheCallerIsActive() = runTest {
        for (stage in listOf("pair", "connect")) {
            val setupState = MutableStateFlow(AdbSetupState())
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair") withTimeout(1000) { awaitCancellation() } else Result.Success(Unit)
                }
                coEvery { connect(any()) } coAnswers { withTimeout(1000) { awaitCancellation() } }
            }
            val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
            pairing.start()
            runCurrent()
            pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
            runCurrent()
            val expected = if (stage == "pair") "Pairing timed out. Keep the pairing code dialog open and enter its current code again."
            else "Paired, but connection timed out. Check Wireless debugging is on, then start pairing again."
            assertEquals(expected, pairing.state.value.message)
            assertEquals(AdbSetupStatusKind.Error, pairing.state.value.kind)
            assertTrue(pairing.state.value is PairingStatus.Waiting)
        }
    }

    @Test
    fun anOwnersTimeoutDoesNotPublishARetryablePairingFailure() = runTest {
        for (stage in listOf("pair", "connect")) {
            val setupState = MutableStateFlow(AdbSetupState())
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair") awaitCancellation() else Result.Success(Unit)
                }
                coEvery { connect(any()) } coAnswers { awaitCancellation() }
            }
            val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
            pairing.start()
            runCurrent()
            val result = withTimeoutOrNull(1000) {
                pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
            }
            runCurrent()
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
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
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
            val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
            pairing.start()
            runCurrent()
            val old = launch { pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456") }
            entered.await()
            pairing.prepareAttempt()
            pairing.start()
            runCurrent()
            val restarted = pairing.state.value
            released.complete(Unit)
            old.join()
            runCurrent()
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
            coEvery { discoverEndpoint(any()) } returns Result.Success(AdbEndpoint("phone", 12345))
            coEvery { pair(any(), any()) } coAnswers {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val pairing = AdbPairing(mockAdbConnection(), setup, mockAdbAuthorizationTimeout(), mockDispatchers(StandardTestDispatcher(testScheduler)))
        pairing.start()
        runCurrent()
        val token = (pairing.state.value as PairingStatus.Waiting).replyToken
        val first = launch { pairing.pairAndConnect(token, "123456") }
        entered.await()
        pairing.pairAndConnect(token, "123456")
        coVerify(exactly = 1) { setup.pair(any(), any()) }
        first.cancelAndJoin()
    }
}
