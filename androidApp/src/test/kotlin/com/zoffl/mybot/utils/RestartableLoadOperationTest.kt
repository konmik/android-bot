package com.zoffl.mybot.utils

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RestartableLoadOperationTest {
    @Test
    fun replacementStartsBeforeCancelledWorkFinishesAndOnlyPublishesTheReplacement() = runTest {
        for (fails in listOf(false, true)) {
            var starts = 0
            val release = CompletableDeferred<Unit>()
            val published = mutableListOf<Result<Int, String>>()
            val restart = restartableLoadOperation(
                load = {
                    val invocation = ++starts
                    if (invocation == 1) withContext(NonCancellable) {
                        release.await()
                        if (fails) throw IllegalStateException("late failure")
                    }
                    Result.Success(invocation)
                },
                exceptionToFailure = { it.message.orEmpty() },
                onResult = published::add,
            )
            try {
                restart()
                runCurrent()
                assertEquals(1, starts)
                restart()
                runCurrent()
                assertEquals(2, starts)
                assertFalse(release.isCompleted)
                assertEquals(2, published.single().assertSuccess())
            } finally { release.complete(Unit) }
            runCurrent()
            assertEquals(1, published.size)
        }
    }

    @Test
    fun loadingExceptionsBecomeFailuresAndCancellationRemainsCancellation() = runTest {
        val error = IllegalArgumentException("failed")
        val published = mutableListOf<Result<Int, Exception>>()
        val failure = restartableLoadOperation<Int, Exception>(load = { throw error }, exceptionToFailure = { it }, onResult = published::add)
        failure()
        runCurrent()
        assertSame(error, published.single().assertFailure())
        published.clear()
        val cancelled = restartableLoadOperation<Int, Exception>(load = { throw CancellationException("cancelled") }, exceptionToFailure = { it }, onResult = published::add)
        cancelled()
        runCurrent()
        assertTrue(published.isEmpty())
    }

    @Test
    fun callbackErrorsAreNotConvertedIntoLoadingFailures() = runTest {
        val error = IllegalStateException("callback failed")
        val failures = mutableListOf<Throwable>()
        var conversions = 0
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, failure -> failures += failure })
        try {
            val restart = scope.restartableLoadOperation(
                load = { Result.Success(1) },
                exceptionToFailure = { conversions++; it.message.orEmpty() },
                onResult = { throw error },
            )
            restart()
            runCurrent()
            assertEquals(0, conversions)
            assertSame(error, failures.single())
        } finally { scope.cancel() }
    }

    @Test
    fun scopeCancellationOwnsTheLoadLifetime() = runTest {
        var cancelled = false
        val published = mutableListOf<Result<Int, Exception>>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val restart = scope.restartableLoadOperation<Int, Exception>(
            load = { try { awaitCancellation() } finally { cancelled = true } },
            exceptionToFailure = { it },
            onResult = published::add,
        )
        restart()
        runCurrent()
        scope.cancel()
        runCurrent()
        assertTrue(cancelled)
        assertTrue(published.isEmpty())
    }
    @Test
    fun aReloadFromTheCompletionCallbackStillCancelsItsSuccessorWhenReplaced() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val second = CompletableDeferred<Result<Int, String>>()
        val published = mutableListOf<Int>()
        var starts = 0
        lateinit var reload: () -> Unit
        reload = scope.restartableLoadOperation(
            load = {
                val invocation = ++starts
                if (invocation == 2) second.await() else Result.Success(invocation)
            },
            exceptionToFailure = { it.message.orEmpty() },
            onResult = { result ->
                val value = result.assertSuccess()
                if (value == 1) reload() else published.add(value)
            },
        )
        try {
            reload()
            assertEquals(2, starts)
            reload()
            assertEquals(listOf(3), published)
            second.complete(Result.Success(2))
            runCurrent()
            assertEquals(listOf(3), published)
        } finally { scope.cancel() }
    }

}
