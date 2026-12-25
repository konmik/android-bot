package com.zoffl.android.bot.result

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map

import kotlin.coroutines.cancellation.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class ResultTest {
    @Test
    fun successTransformsItsValueAndFailureSkipsTheTransform() {
        assertEquals(Result.Success(6), Result.Success(3).map { it * 2 })
        val failure: Result<Int, String> = Result.Failure("unavailable")
        var transformed = false
        assertSame(failure, failure.map { transformed = true; it * 2 })
        assertFalse(transformed)
    }

    @Test
    fun chainingKeepsTheCorrectBranch() {
        val success: Result<Int, String> = Result.Success(3)
        assertEquals(Result.Success(6), success.flatMap { Result.Success(it * 2) })
        assertEquals(Result.Failure("bad input"), success.flatMap { Result.Failure("bad input") })
        val failure: Result<Int, String> = Result.Failure("unavailable")
        var chained = false
        assertSame(failure, failure.flatMap { chained = true; Result.Success(it) })
        assertFalse(chained)
        assertEquals(3, success.fold({ it }, { -1 }))
        assertEquals(-1, failure.fold({ it }, { -1 }))
        assertEquals(4, failure.getOrElse { 4 })
    }

    @Test
    fun boundaryCaptureReturnsErrorDataAndPreservesCancellation() {
        assertEquals(Result.Success(3), captureResult("failed") { 3 })
        assertEquals(Result.Failure("failed"), captureResult("failed") { throw IllegalStateException("native failure") })
        assertEquals(Result.Failure(14), captureResult({ it.message.orEmpty().length }) { throw IllegalStateException("native failure") })
        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, assertThrows(CancellationException::class.java) { captureResult("failed") { throw cancelled }.assertSuccess() })
    }
    @Test
    fun unitFailuresRunTheHandlerWithoutAThrowingUnwrap() {
        var message: String? = null
        val failure: Result<Unit, String> = Result.Failure("unavailable")
        failure.handleFailure { message = it }
        assertEquals("unavailable", message)
        val success: Result<Unit, String> = Result.Success(Unit)
        success.handleFailure { message = "unexpected" }
        assertEquals("unavailable", message)
    }

}
