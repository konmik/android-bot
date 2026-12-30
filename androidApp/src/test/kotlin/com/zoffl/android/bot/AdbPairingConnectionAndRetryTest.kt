package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbEndpoint
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.stateful.device.kind
import com.zoffl.android.bot.stateful.device.messageRes
import com.zoffl.android.bot.stateful.device.replyToken
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingConnectionAndRetryTest {
    private fun mockTimeout(
        state: StateFlow<AdbAuthorizationTimeoutState> = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = true)),
    ): AdbAuthorizationTimeout = mockk {
        every { this@mockk.state } returns state
        every { startObserving() } just runs
        coEvery { refresh() } answers { Result.Success(state.value.disabled) }
    }

    private fun mockDiscovery(
        result: Result<List<AdbEndpoint>, String> = Result.Success(listOf(AdbEndpoint("phone", 12345))),
    ): AdbDiscovery = mockk {
        every { endpoints(any()) } returns flowOf(result)
    }

    @Test
    fun replyReturnsOnlyAfterTheConnectionCompletes() = runTest {
        val connecting = CompletableDeferred<Unit>()
        val connected = CompletableDeferred<Unit>()
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setupState = MutableStateFlow(AdbSetupState())
        val pairingClient = mockk<AdbPairingClient> {
            coEvery { pair(12345, "123456") } returns Result.Success(Unit)
        }
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { connect(12345) } coAnswers {
                connecting.complete(Unit)
                connected.await()
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockTimeout(),
            mockDiscovery(),
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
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
            val pairingClient = mockk<AdbPairingClient> {
                coEvery { pair(12345, "123456") } coAnswers {
                    if (stage == "pair") waitForCancellation() else Result.Success(Unit)
                }
            }
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { connect(12345) } coAnswers { waitForCancellation() }
            }
            val pairing = AdbPairing(
                mockAdbConnection(),
                setup,
                mockTimeout(),
                mockDiscovery(),
                pairingClient,
                mockDispatchers(StandardTestDispatcher(testScheduler)),
            )
            pairing.start()
            runCurrent()
            val operation = launch { pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456") }
            entered.await()
            operation.cancelAndJoin()
            runCurrent()
            assertTrue(cancelled)
            assertTrue(operation.isCancelled)
            assertEquals(R.string.adb_pairing_status_cancelled, pairing.state.value.messageRes)
            assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        }
    }

    @Test
    fun rejectedSixDigitCodeFailsBeforeConnectingAndCanBeRetried() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val pairingClient = mockk<AdbPairingClient> {
            coEvery { pair(12345, "000000") } returnsMany listOf(Result.Failure("Wrong code"), Result.Success(Unit))
        }
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { connect(12345) } coAnswers {
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockTimeout(),
            mockDiscovery(),
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "000000")
        runCurrent()
        assertEquals(R.string.adb_pairing_status_failed, pairing.state.value.messageRes)
        coVerify(exactly = 0) { setup.connect(any()) }
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "000000")
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
    }

    @Test
    fun unavailablePairingEndpointHasABoundedActionableFailure() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val discovery = mockk<AdbDiscovery> {
            every { endpoints(any()) } returns flow { awaitCancellation() }
        }
        val pairingClient = mockk<AdbPairingClient>()
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(
            mockAdbConnection(),
            setup,
            mockTimeout(),
            discovery,
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertEquals(30_000L, testScheduler.currentTime)
        assertEquals(R.string.adb_pairing_status_timeout, pairing.state.value.messageRes)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun connectionFailureAfterPairingShowsAConnectionError() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val pairingClient = mockk<AdbPairingClient> {
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
        }
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { connect(any()) } returns Result.Failure("Connection refused")
        }
        val pairing = AdbPairing(
            mockAdbConnection(),
            setup,
            mockTimeout(),
            mockDiscovery(),
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertEquals(R.string.adb_pairing_status_connection_failed, pairing.state.value.messageRes)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun unavailableConnectionAfterPairingHasABoundedFailure() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val pairingClient = mockk<AdbPairingClient> {
            coEvery { pair(any(), any()) } returns Result.Success(Unit)
        }
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { connect(any()) } coAnswers { awaitCancellation() }
        }
        val pairing = AdbPairing(
            mockAdbConnection(),
            setup,
            mockTimeout(),
            mockDiscovery(),
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertEquals(45_000L, testScheduler.currentTime)
        assertEquals(R.string.adb_pairing_status_connection_timeout, pairing.state.value.messageRes)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun operationTimeoutsRemainRetryableWhileTheCallerIsActive() = runTest {
        for (stage in listOf("pair", "connect")) {
            val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
            val setupState = MutableStateFlow(AdbSetupState())
            var attempts = 0
            val pairingClient = mockk<AdbPairingClient> {
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair" && attempts++ == 0) awaitCancellation() else Result.Success(Unit)
                }
            }
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { connect(any()) } coAnswers {
                    if (stage == "connect" && attempts++ == 0) awaitCancellation()
                    connectionState.value = AdbConnectionState.Connected()
                    Result.Success(Unit)
                }
            }
            val pairing = AdbPairing(
                mockAdbConnection(connectionState),
                setup,
                mockTimeout(),
                mockDiscovery(),
                pairingClient,
                mockDispatchers(StandardTestDispatcher(testScheduler)),
            )
            pairing.start()
            runCurrent()
            pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
            runCurrent()
            val expected = if (stage == "pair") R.string.adb_pairing_status_timeout
            else R.string.adb_pairing_status_connection_timeout
            assertEquals(expected, pairing.state.value.messageRes)
            assertEquals(AdbSetupStatusKind.Error, pairing.state.value.kind)
            assertTrue(pairing.state.value is PairingStatus.Waiting)

            pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
            runCurrent()
            assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
            assertTrue(pairing.state.value is PairingStatus.Finished)
        }
    }

    @Test
    fun anOwnersTimeoutDoesNotPublishARetryablePairingFailure() = runTest {
        for (stage in listOf("pair", "connect")) {
            val setupState = MutableStateFlow(AdbSetupState())
            val pairingClient = mockk<AdbPairingClient> {
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair") awaitCancellation() else Result.Success(Unit)
                }
            }
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { connect(any()) } coAnswers { awaitCancellation() }
            }
            val pairing = AdbPairing(
                mockAdbConnection(),
                setup,
                mockTimeout(),
                mockDiscovery(),
                pairingClient,
                mockDispatchers(StandardTestDispatcher(testScheduler)),
            )
            pairing.start()
            runCurrent()
            val result = withTimeoutOrNull(1000) {
                pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
            }
            runCurrent()
            assertNull(result)
            assertEquals(R.string.adb_pairing_status_cancelled, pairing.state.value.messageRes)
            assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        }
    }

    @Test
    fun replacingAnAttemptRejectsItsLateResults() = runTest {
        for (stage in listOf("pair", "connect")) {
            val entered = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val setupState = MutableStateFlow(AdbSetupState())
            val pairingClient = mockk<AdbPairingClient> {
                coEvery { pair(any(), any()) } coAnswers {
                    if (stage == "pair") {
                        entered.complete(Unit)
                        released.await()
                    }
                    Result.Success(Unit)
                }
            }
            val setup = mockk<AndroidAdbSetup> {
                every { state } returns setupState
                coEvery { connect(any()) } coAnswers {
                    entered.complete(Unit)
                    released.await()
                    Result.Success(Unit)
                }
            }
            val pairing = AdbPairing(
                mockAdbConnection(),
                setup,
                mockTimeout(),
                mockDiscovery(),
                pairingClient,
                mockDispatchers(StandardTestDispatcher(testScheduler)),
            )
            pairing.start()
            runCurrent()
            val old = launch { pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456") }
            entered.await()
            val token = pairing.prepareAttempt()
            pairing.start(token)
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
        val pairingClient = mockk<AdbPairingClient> {
            coEvery { pair(any(), any()) } coAnswers {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(
            mockAdbConnection(),
            setup,
            mockTimeout(),
            mockDiscovery(),
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        val token = (pairing.state.value as PairingStatus.Waiting).replyToken
        val first = launch { pairing.pairAndConnect(token, "123456") }
        entered.await()
        pairing.pairAndConnect(token, "123456")
        coVerify(exactly = 1) { pairingClient.pair(any(), any()) }
        val activeToken = (pairing.state.value as PairingStatus.Pairing).replyToken
        pairing.pairAndConnect(activeToken, "bad")
        pairing.pairAndConnect(activeToken, "654321")
        assertTrue(pairing.state.value is PairingStatus.Pairing)
        coVerify(exactly = 1) { pairingClient.pair(any(), any()) }
        first.cancelAndJoin()
    }
}
