package com.zoffl.mybot.utils

import com.zoffl.mybot.result.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

fun <T, E> CoroutineScope.restartableLoadOperation(
    load: suspend () -> Result<T, E>,
    exceptionToFailure: (Exception) -> E,
    onResult: (Result<T, E>) -> Unit,
): () -> Unit {
    var job: Job? = null
    return {
        job?.cancel()
        job = launch {
            val result = try {
                load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.Failure(exceptionToFailure(error))
            }
            currentCoroutineContext().ensureActive()
            onResult(result)
        }
    }
}

fun <T> CoroutineScope.restartableLoadOperation(
    load: suspend () -> Result<T, Exception>,
    onResult: (Result<T, Exception>) -> Unit,
): () -> Unit = restartableLoadOperation(
    load = load,
    exceptionToFailure = { it },
    onResult = onResult,
)
