package com.zoffl.android.bot.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.gateway.device.AdbEndpoint
import com.zoffl.android.bot.gateway.device.awaitAdbEndpoint

class AdbEndpointAwaitTest {
    @Test
    fun selectingTheFirstEndpointStopsDiscoveryAndReleasesItsResources() = runTest {
        val first = AdbEndpoint("first", 1234)
        val second = AdbEndpoint("second", 5678)
        var stopped = false
        val source = flow {
            try {
                emit(Result.Success(emptyList()))
                emit(Result.Success(listOf(first, second)))
                awaitCancellation()
            } finally { stopped = true }
        }
        assertEquals(first, source.awaitAdbEndpoint().assertSuccess())
        assertTrue(stopped)
    }

    @Test
    fun discoveryFailuresAreReturnedWithoutWaitingForAnEndpoint() = runTest {
        val source = flowOf(Result.Success(emptyList<AdbEndpoint>()), Result.Failure("Discovery failed"))
        assertEquals("Discovery failed", source.awaitAdbEndpoint().assertFailure())
    }

    @Test
    fun aCompletedDiscoveryWithoutEndpointsReturnsAFailure() = runTest {
        for (source in listOf(emptyFlow(), flowOf(Result.Success(emptyList<AdbEndpoint>())))) {
            assertEquals("Wireless debugging discovery stopped before finding this phone.", source.awaitAdbEndpoint().assertFailure())
        }
    }

    @Test
    fun aDiscoveryIoFailureBecomesAResultAtTheStreamBoundary() = runTest {
        val source = flow<Result<List<AdbEndpoint>, String>> { throw IOException("Discovery transport closed") }
        assertEquals("Wireless debugging discovery failed.", source.awaitAdbEndpoint().assertFailure())
    }

    @Test
    fun cancellingTheOwnerClosesDiscoveryWithoutPublishingAFailure() = runTest {
        val entered = CompletableDeferred<Unit>()
        var stopped = false
        val published = mutableListOf<Result<AdbEndpoint, String>>()
        val source = flow<Result<List<AdbEndpoint>, String>> {
            try { entered.complete(Unit); awaitCancellation() } finally { stopped = true }
        }
        val attempt = launch { published.add(source.awaitAdbEndpoint()) }
        entered.await()
        attempt.cancelAndJoin()
        assertTrue(attempt.isCancelled)
        assertTrue(stopped)
        assertTrue(published.isEmpty())
    }
}
