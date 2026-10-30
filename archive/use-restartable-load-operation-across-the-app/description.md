# Task name
Use restartableLoadOperation across the app

## Task description
Add the agreed restartableLoadOperation to utils. Make all ViewModels, services, repositories, and other components use it for restartable loading. Remove load counters, job references, and repeated scope and cancellation handling from callers. Do not cancel loading on pause. Pause cancellation does not prevent loading or save time and increases complexity.

## Details
- Use the existing application Result type.
- Provide a generic overload with exceptionToFailure and one onResult callback for both success and failure.
- Provide an overload without E that uses Exception as the error type and delegates with exceptionToFailure = { it }.
- Return a function that cancels the previous load and starts a replacement using ordinary launch. Do not use CoroutineStart.LAZY or wait for the previous load to finish.
- Rethrow CancellationException. Convert other loading exceptions into Result.Failure. Call ensureActive before publishing the result so a cancelled load cannot publish success or failure.
- Keep onResult outside the loading try/catch so callback errors are not converted into loading failures.
- Keep work owned by the supplied CoroutineScope. Remove cancellation of loads from pause callbacks.
- Replace equivalent restartable loading logic throughout the app. Preserve the behavior of saves, backups, and other operations that must not restart on repeated calls.
- Verify replacement loads start immediately and cancelled loads cannot publish late success or failure. Use deterministic coroutine tests.

```kotlin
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
```
