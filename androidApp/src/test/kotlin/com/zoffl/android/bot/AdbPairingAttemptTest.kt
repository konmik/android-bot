package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbEndpoint
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.android.bot.stateful.device.AdbConnection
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
import io.mockk.verify
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingAttemptTest {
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

    private fun mockPairingClient(
        result: Result<Unit, String> = Result.Success(Unit),
    ): AdbPairingClient = mockk {
        coEvery { pair(any(), any()) } returns result
    }

    @Test
    fun losingControlDuringTheFinalTimeoutCheckCannotCompletePairing() = runTest {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val timeout = mockTimeout()
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState())
            coEvery { connect(any()) } coAnswers {
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            timeout,
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        verify(exactly = 0) { timeout.startObserving() }
        pairing.start()
        verify(exactly = 1) { timeout.startObserving() }
        runCurrent()
        coEvery { timeout.refresh() } coAnswers {
            entered.complete(Unit)
            released.await()
            Result.Success(true)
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
        val pairingClient = mockPairingClient()
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState())
            coEvery { connect(any()) } coAnswers {
                connectionState.value = AdbConnectionState.Connected()
                Result.Success(Unit)
            }
        }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockTimeout(timeoutState),
            mockDiscovery(),
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        pairing.pairAndConnect((pairing.state.value as PairingStatus.Waiting).replyToken, "123456")
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.DisablingTimeout)
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        coVerify(exactly = 1) { pairingClient.pair(any(), any()) }
        coVerify(exactly = 1) { setup.connect(any()) }
    }

    @Test
    fun aDelayedTimeoutCheckCannotReplaceANewerPairingAttempt() = runTest {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val timeout = mockTimeout()
        coEvery { timeout.refresh() } coAnswers {
            entered.complete(Unit)
            released.await()
            Result.Success(true)
        }
        val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()) }
        val pairing = AdbPairing(
            mockAdbConnection(),
            setup,
            timeout,
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        val first = launch { pairing.start() }
        entered.await()
        coEvery { timeout.refresh() } returns Result.Success(true)
        val token = pairing.prepareAttempt()
        pairing.start(token)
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
        val timeout = mockTimeout()
        coEvery { timeout.refresh() } coAnswers { awaitCancellation() }
        val setup = mockk<AndroidAdbSetup> { every { state } returns MutableStateFlow(AdbSetupState()) }
        val pairing = AdbPairing(
            mockAdbConnection(),
            setup,
            timeout,
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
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
        val pairingClient = mockPairingClient()
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockTimeout(timeoutState),
            mockDiscovery(),
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.DisablingTimeout)
        assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Finished)
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        coVerify(exactly = 0) { pairingClient.pair(any(), any()) }
    }

    @Test
    fun disablingTimeoutBeforeConnectingStillWaitsForTheConnection() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockTimeout(timeoutState),
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        assertEquals(R.string.adb_pairing_status_disable_timeout_and_pair, pairing.state.value.messageRes)
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertTrue(pairing.state.value is PairingStatus.Waiting)
        assertEquals(R.string.adb_pairing_status_open_wireless_debugging, pairing.state.value.messageRes)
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
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockTimeout(timeoutState),
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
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
            val pairing = AdbPairing(
                mockAdbConnection(connectionState),
                setup,
                mockTimeout(timeoutState),
                mockDiscovery(),
                mockPairingClient(),
                mockDispatchers(StandardTestDispatcher(testScheduler)),
            )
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
        val pairing = AdbPairing(
            connection,
            setup,
            mockTimeout(),
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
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
        val pairing = AdbPairing(
            connection,
            setup,
            mockTimeout(),
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        runCurrent()
        pairing.start()
        setupState.value = setupState.value.copy(setupGeneration = 1)
        val token = pairing.prepareAttempt()
        pairing.start(token)
        runCurrent()
        val restarted = pairing.state.value
        runCurrent()
        assertEquals(restarted, pairing.state.value)
        assertTrue(pairing.state.value is PairingStatus.Waiting)
    }

    @Test
    fun aTimedOutSessionRejectsLateReplies() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val discovery = mockDiscovery()
        val pairingClient = mockPairingClient()
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { connect(any()) } returns Result.Success(Unit)
        }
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
        val token = (pairing.state.value as PairingStatus.Waiting).replyToken
        advanceTimeBy(5.minutes)
        runCurrent()
        val expired = pairing.state.value
        pairing.pairAndConnect(token, "123456")
        pairing.cancel(token)
        runCurrent()
        assertEquals(expired, pairing.state.value)
        verify(exactly = 0) { discovery.endpoints(any()) }
        coVerify(exactly = 0) { setup.disconnect() }
    }

    @Test
    fun cancellingFinishesWithoutDisconnectingDeviceControl() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(
            mockAdbConnection(),
            setup,
            mockTimeout(),
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()

        pairing.cancel((pairing.state.value as PairingStatus.Waiting).replyToken)
        runCurrent()

        assertTrue(pairing.state.value is PairingStatus.Finished)
        assertEquals(R.string.adb_pairing_status_cancelled, pairing.state.value.messageRes)
        coVerify(exactly = 0) { setup.disconnect() }
    }

    @Test
    fun startResetsStateAndObservesDependencies() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(
            connection,
            setup,
            mockTimeout(),
            mockDiscovery(),
            mockPairingClient(),
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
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
    fun pairAndConnectIgnoresCallsOutsideWaitingStage() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
        val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = false))
        val discovery = mockDiscovery()
        val pairingClient = mockPairingClient()
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockTimeout(timeoutState),
            discovery,
            pairingClient,
            mockDispatchers(StandardTestDispatcher(testScheduler)),
        )
        pairing.start()
        runCurrent()
        val disabling = pairing.state.value as PairingStatus.DisablingTimeout
        pairing.pairAndConnect(disabling.replyToken, "123456")
        pairing.pairAndConnect(disabling.replyToken, "bad")
        runCurrent()
        assertEquals(disabling, pairing.state.value)
        verify(exactly = 0) { discovery.endpoints(any()) }
        coVerify(exactly = 0) { pairingClient.pair(any(), any()) }
    }
}
