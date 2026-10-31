package com.zoffl.mybot.result

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class OperationTest {
    @Test
    fun successWrapsTheValueAfterSuspension() = runTest {
        val result = operation("load catalog") {
            yield()
            7
        }
        assertEquals(Result.Success(7), result)
    }

    @Test
    fun exceptionsKeepTheirCauseAndCancellationEscapes() {
        val cause = IllegalStateException("offline")
        val error = operation("load catalog") { throw cause }.assertFailure()
        assertEquals("Failed to load catalog", error.message)
        assertSame(cause, error.exception)
        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            operation("load catalog") { throw cancelled }.assertSuccess()
        })
    }
}
