package com.zoffl.mybot

import com.zoffl.mybot.fixtures.mockAdbAuthorizationTimeout
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.device.AdbEndpoint
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.device.kind
import com.zoffl.mybot.stateful.device.message
import com.zoffl.mybot.stateful.device.replyToken
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingConnectionAndRetryTest {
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
