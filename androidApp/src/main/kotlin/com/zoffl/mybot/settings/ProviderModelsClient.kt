package com.zoffl.mybot.settings

import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.flatMap
import com.zoffl.mybot.result.map
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface Loadable<out T> {
    data object IsLoading : Loadable<Nothing>
    data class State<T>(val value: T) : Loadable<T>
}

class ProviderModelsClient(
    private val catalogs: ProviderCatalogRepository,
    private val worker: ProviderWorker,
    private val commands: ProviderCatalogCommands,
    ioDispatcher: CoroutineDispatcher,
) : ProviderSession, AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val loadState = MutableStateFlow<Loadable<Result<Unit, String>>>(Loadable.IsLoading)
    private var pendingLoad: CompletableDeferred<Result<Unit, String>>? = null
    override val state = combine(catalogs.state, worker.state, loadState, ::project)
        .stateIn(scope, SharingStarted.Eagerly, Readiness.Loading)

    private fun project(data: ProviderCatalogData, worker: ProviderWorkerState, load: Loadable<Result<Unit, String>>): ProviderState {
        if (worker.connection == ProviderConnectionStatus.Closed) return Readiness.NotSetUp
        val catalog = data.catalog
        val failure = ((load as? Loadable.State)?.value as? Result.Failure)?.error
        val error = failure?.takeIf { it.isNotBlank() } ?: failure?.let { "Could not load provider settings." }
        val busy = worker.busy || catalog?.refreshing == true
        val defaultModel = catalog?.authenticatedDefaultModel
        return when {
            catalog != null && defaultModel != null -> Readiness.Ready(ProviderSessionState(catalog, catalog.displayModels.first { it.ref == defaultModel }, busy))
            catalog != null || error != null -> Readiness.Partial(ProviderSetupState(catalog, error.takeIf { catalog == null }, busy))
            else -> Readiness.Loading
        }
    }

    private suspend fun awaitPublished() {
        state.first { it == project(catalogs.state.value, worker.state.value, loadState.value) }
    }

    private suspend fun loadCatalog(): Result<Unit, String> {
        var start = false
        val pending = synchronized(this) {
            if (!scope.isActive || worker.state.value.connection == ProviderConnectionStatus.Closed) return Result.Failure("Provider settings are closed.")
            if (catalogs.state.value.catalog != null) {
                loadState.value = Loadable.State(Result.Success(Unit))
                return Result.Success(Unit)
            }
            pendingLoad ?: CompletableDeferred<Result<Unit, String>>(scope.coroutineContext[Job]).also {
                pendingLoad = it
                loadState.value = Loadable.IsLoading
                start = true
            }
        }
        if (start) scope.launch {
            try {
                val result = captureResult({ it.message ?: "Could not load provider settings." }) { commands.getCatalog() }.flatMap { it }.map { }
                synchronized(this@ProviderModelsClient) {
                    if (scope.isActive) loadState.value = Loadable.State(result)
                    pendingLoad = null
                }
                pending.complete(result)
            } catch (cancelled: CancellationException) {
                synchronized(this@ProviderModelsClient) { pendingLoad = null }
                pending.cancel(cancelled)
                throw cancelled
            }
        }
        return pending.await()
    }

    override suspend fun load(): Result<Unit, String> = loadCatalog().also { awaitPublished() }
    override suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String> =
        commands.signIn(provider, method, interaction).also { awaitPublished() }
    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> =
        commands.query(query)
    override suspend fun refresh(): Result<Unit, String> = commands.refresh().also { awaitPublished() }
    override suspend fun setDefault(model: ModelRef): Result<Unit, String> =
        commands.setDefault(model).also { awaitPublished() }

    fun setUiVisible(visible: Boolean) = worker.setUiVisible(visible)

    override fun close() {
        synchronized(this) { pendingLoad?.cancel() }
        worker.close()
        scope.launch { state.first { it == Readiness.NotSetUp }; scope.cancel() }
    }
}
