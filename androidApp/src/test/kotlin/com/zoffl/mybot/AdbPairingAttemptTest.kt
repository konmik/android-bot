package com.zoffl.mybot

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.service.adb.AdbPairingService
import com.zoffl.mybot.service.adb.AdbPairingService.Companion.PairingFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdbPairingAttemptTest {
    @Test
    fun rejectedSixDigitCodeFailsBeforeConnectingAndCanBeRetried() = runTest {
        assertTrue(AdbPairingService.isValidPairingCode("000000"))
        var connected = false
        var paired = false
        val failure = AdbPairingService.runPairingAttempt(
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
        AdbPairingService.runPairingAttempt(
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
        val failure = AdbPairingService.runPairingAttempt(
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
        val failure = AdbPairingService.runPairingAttempt(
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
        val failure = AdbPairingService.runPairingAttempt(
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
                published.add(AdbPairingService.runPairingAttempt(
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
                AdbPairingService.runPairingAttempt(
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
