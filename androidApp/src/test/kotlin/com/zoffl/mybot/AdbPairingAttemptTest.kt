package com.zoffl.mybot

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.gateway.device.AdbDiscovery
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AdbPairing.Companion.PairingFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingAttemptTest {
    @Test
    fun runResetsStateAndObservesDependenciesUntilItsCallerIsCancelled() = runTest {
        val setupState = MutableStateFlow(AdbSetupState())
        val connectionState = MutableStateFlow(AdbConnectionState())
        val setup = mockk<AndroidAdbSetup> { every { state } returns setupState }
        val connection = mockk<AdbConnection> { every { state } returns connectionState }
        val pairing = AdbPairing(connection, setup, StandardTestDispatcher(testScheduler))
        val first = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { pairing.run() }
        runCurrent()
        connectionState.value = connectionState.value.copy(connected = true)
        runCurrent()
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        assertTrue(pairing.state.value.finished)
        first.cancelAndJoin()

        connectionState.value = connectionState.value.copy(connected = false)
        val second = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { pairing.run() }
        runCurrent()
        assertEquals(AdbSetupStatusKind.Info, pairing.state.value.kind)
        assertFalse(pairing.state.value.finished)
        setupState.value = setupState.value.copy(setupGeneration = 1)
        runCurrent()
        assertTrue(pairing.state.value.finished)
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
        val setup = mockk<AndroidAdbSetup> {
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
            pairing.reply(pairing.state.value.replyToken, "123456")
            returned = true
        }
        connecting.await()
        assertFalse(returned)
        assertEquals(AdbSetupStatusKind.Progress, pairing.state.value.kind)
        connected.complete(Unit)
        operation.join()
        assertTrue(returned)
        assertEquals(AdbSetupStatusKind.Success, pairing.state.value.kind)
        assertTrue(pairing.state.value.finished)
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
            val setup = mockk<AndroidAdbSetup> {
                coEvery { discoverEndpoint(any()) } returns Result.Success(AdbDiscovery.Endpoint("phone", 12345))
                coEvery { pair(12345, "123456") } coAnswers {
                    if (stage == "pair") waitForCancellation() else Result.Success(Unit)
                }
                coEvery { connect(12345) } coAnswers { waitForCancellation() }
            }
            val pairing = AdbPairing(mockk(), setup, StandardTestDispatcher(testScheduler))
            pairing.start()
            val operation = launch { pairing.reply(pairing.state.value.replyToken, "123456") }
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
        assertTrue(AdbPairing.isValidPairingCode("000000"))
        var connected = false
        var paired = false
        val failure = AdbPairing.runPairingAttempt(
            pair = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
Result.Failure("Pairing authentication failed")
} },
            connect = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
connected = true; Result.Success(Unit)
} },
            onPaired = mockk<() -> Unit> { every { this@mockk.invoke() } answers {
paired = true
} }
        )
        assertEquals(PairingFailure.PairingFailed, failure.assertFailure())
        assertTrue(failure.assertFailure().message.contains("wrong or expired"))
        assertFalse(paired)
        assertFalse(connected)
        AdbPairing.runPairingAttempt(
            pair = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
Result.Success(Unit)
} }, connect = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
connected = true; Result.Success(Unit)
} }, onPaired = mockk<() -> Unit> { every { this@mockk.invoke() } answers {
paired = true
} }
        ).assertSuccess()
        assertTrue(paired)
        assertTrue(connected)
    }

    @Test
    fun unavailablePairingEndpointHasABoundedActionableFailure() = runTest {
        val failure = AdbPairing.runPairingAttempt(
            pair = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
awaitCancellation()
} },
            connect = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
error("Connection must not start")
} },
            onPaired = mockk<() -> Unit> { every { this@mockk.invoke() } answers {
error("Pairing did not finish")
} }
        )
        assertEquals(30_000L, testScheduler.currentTime)
        assertEquals(PairingFailure.PairingTimeout, failure.assertFailure())
        assertTrue(failure.assertFailure().message.contains("pairing code dialog"))
    }

    @Test
    fun connectionFailureAfterPairingShowsAConnectionError() = runTest {
        var paired = false
        val failure = AdbPairing.runPairingAttempt(
            pair = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
Result.Success(Unit)
} },
            connect = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
Result.Failure("Connection refused")
} },
            onPaired = mockk<() -> Unit> { every { this@mockk.invoke() } answers {
paired = true
} }
        )
        assertTrue(paired)
        assertEquals(PairingFailure.ConnectionFailed, failure.assertFailure())
        assertTrue(failure.assertFailure().message.startsWith("Paired, but connection failed."))
    }

    @Test
    fun unavailableConnectionAfterPairingHasABoundedFailure() = runTest {
        val failure = AdbPairing.runPairingAttempt(
            pair = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
Result.Success(Unit)
} }, connect = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
awaitCancellation()
} }, onPaired = mockk<() -> Unit> { every { this@mockk.invoke() } answers {

} }
        )
        assertEquals(45_000L, testScheduler.currentTime)
        assertEquals(PairingFailure.ConnectionTimeout, failure.assertFailure())
        assertTrue(failure.assertFailure().message.startsWith("Paired, but connection timed out."))
    }

    @Test
    fun cancellationNeverBecomesARetryableFailure() = runTest {
        for (stage in listOf("pair", "connect")) {
            val entered = CompletableDeferred<Unit>()
            var cancelled = false
            val published = mutableListOf<Result<Unit, PairingFailure>>()
            suspend fun waitForCancellation(): Result<Unit, String> {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled = true }
            }
            val attempt = launch {
                published.add(AdbPairing.runPairingAttempt(
                    pair = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
if (stage == "pair") waitForCancellation() else Result.Success(Unit)
} },
                    connect = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
waitForCancellation()
} },
                    onPaired = mockk<() -> Unit> { every { this@mockk.invoke() } answers {

} }
                ))
            }
            entered.await()
            attempt.cancelAndJoin()
            assertTrue(attempt.isCancelled)
            assertTrue(cancelled)
            assertTrue(published.isEmpty())
        }
    }

    @Test
    fun anOwnersTimeoutDoesNotPublishARetryablePairingFailure() = runTest {
        for (stage in listOf("pair", "connect")) {
            var published = false
            val result = withTimeoutOrNull(1000) {
                AdbPairing.runPairingAttempt(
                    pair = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
if (stage == "pair") awaitCancellation() else Result.Success(Unit)
} },
                    connect = mockk<suspend () -> Result<Unit, String>> { coEvery { this@mockk.invoke() } coAnswers {
awaitCancellation()
} },
                    onPaired = mockk<() -> Unit> { every { this@mockk.invoke() } answers {

} }
                ).also { published = true }
            }
            assertNull(result)
            assertFalse(published)
        }
    }
}
