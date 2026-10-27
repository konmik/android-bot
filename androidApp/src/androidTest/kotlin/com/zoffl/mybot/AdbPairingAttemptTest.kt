package com.zoffl.mybot

import com.zoffl.mybot.ui.adb.AdbPairingService
import com.zoffl.mybot.ui.adb.AdbPairingService.Companion.PairingFailure
import java.io.IOException
import kotlinx.coroutines.CancellationException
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
            pair = { throw IOException("Pairing authentication failed") },
            connect = { connected = true },
            onPaired = { paired = true }
        )
        assertEquals(PairingFailure.PairingFailed, failure)
        assertTrue(checkNotNull(failure).message.contains("wrong or expired"))
        assertFalse(paired)
        assertFalse(connected)
        assertNull(AdbPairingService.runPairingAttempt(
            pair = {}, connect = { connected = true }, onPaired = { paired = true }
        ))
        assertTrue(paired)
        assertTrue(connected)
    }

    @Test
    fun unavailablePairingEndpointHasABoundedActionableFailure() = runTest {
        val failure = AdbPairingService.runPairingAttempt(
            pair = { awaitCancellation() },
            connect = { error("Connection must not start") },
            onPaired = { error("Pairing did not finish") }
        )
        assertEquals(30_000L, testScheduler.currentTime)
        assertEquals(PairingFailure.PairingTimeout, failure)
        assertTrue(checkNotNull(failure).message.contains("pairing code dialog"))
    }

    @Test
    fun connectionFailureAfterPairingShowsAConnectionError() = runTest {
        var paired = false
        val failure = AdbPairingService.runPairingAttempt(
            pair = {},
            connect = { throw IOException("Connection refused") },
            onPaired = { paired = true }
        )
        assertTrue(paired)
        assertEquals(PairingFailure.ConnectionFailed, failure)
        assertTrue(checkNotNull(failure).message.startsWith("Paired, but connection failed."))
    }

    @Test
    fun unavailableConnectionAfterPairingHasABoundedFailure() = runTest {
        val failure = AdbPairingService.runPairingAttempt(
            pair = {}, connect = { awaitCancellation() }, onPaired = {}
        )
        assertEquals(45_000L, testScheduler.currentTime)
        assertEquals(PairingFailure.ConnectionTimeout, failure)
        assertTrue(checkNotNull(failure).message.startsWith("Paired, but connection timed out."))
    }

    @Test
    fun cancellationNeverBecomesARetryableFailure() = runTest {
        for (stage in listOf("pair", "connect")) {
            val cancellation = CancellationException("Stopped")
            try {
                AdbPairingService.runPairingAttempt(
                    pair = { if (stage == "pair") throw cancellation },
                    connect = { throw cancellation },
                    onPaired = {}
                )
                error("Cancellation was swallowed")
            } catch (error: CancellationException) {
                assertTrue(error === cancellation)
            }
        }
    }
}
