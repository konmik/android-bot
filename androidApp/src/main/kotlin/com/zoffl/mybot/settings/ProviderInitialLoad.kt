package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.flatMap
import com.zoffl.mybot.result.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface Loadable<out T> {
    data object IsLoading : Loadable<Nothing>
    data class State<T>(val value: T) : Loadable<T>
}

class ProviderInitialLoad(
    private val commands: ProviderCatalogCommands,
    private val catalogs: ProviderCatalogRepository,
    ioDispatcher: CoroutineDispatcher,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val mutableState = MutableStateFlow<Loadable<Result<Unit, String>>>(Loadable.IsLoading)
    val state = mutableState.asStateFlow()
    private var pending: CompletableDeferred<Result<Unit, String>>? = null

    suspend fun load(): Result<Unit, String> {
        var start = false
        val operation = synchronized(this) {
            if (!scope.isActive) return Result.Failure("Provider settings are closed.")
            if (catalogs.state.value.catalog != null) {
                mutableState.value = Loadable.State(Result.Success(Unit))
                return Result.Success(Unit)
            }
            pending ?: CompletableDeferred<Result<Unit, String>>(scope.coroutineContext[Job]).also {
                pending = it
                mutableState.value = Loadable.IsLoading
                start = true
            }
        }
        if (start) scope.launch {
            try {
                val result = captureResult({ it.message ?: "Could not load provider settings." }) { commands.request("get_catalog") }.flatMap { it }.map { Unit }
                synchronized(this@ProviderInitialLoad) {
                    if (scope.isActive) mutableState.value = Loadable.State(result)
                    pending = null
                }
                operation.complete(result)
            } catch (cancelled: CancellationException) {
                synchronized(this@ProviderInitialLoad) {
                    if (scope.isActive) mutableState.value = Loadable.IsLoading
                    pending = null
                }
                operation.cancel(cancelled)
                throw cancelled
            }
        }
        return operation.await()
    }

    override fun close() {
        synchronized(this) { scope.cancel() }
    }
}
