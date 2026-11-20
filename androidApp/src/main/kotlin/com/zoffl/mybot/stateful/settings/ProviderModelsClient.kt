package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.getOrElse
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery

sealed interface Loadable<out T> {
    data object IsLoading : Loadable<Nothing>
    data class State<T>(val value: T) : Loadable<T>
}

class ProviderModelsClient(
    private val catalogs: ProviderCatalogRepository,
    private val worker: ProviderWorker,
    private val commands: ProviderCatalogCommands,
    ioDispatcher: CoroutineDispatcher,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val loadState = MutableStateFlow<Loadable<Result<Unit, String>>>(Loadable.IsLoading)
    private val closed = AtomicBoolean()
    private val pendingLoad = AtomicReference<CompletableDeferred<Result<Unit, String>>?>()
    val state = combine(catalogs.state, worker.state, loadState, ::project)
        .stateIn(scope, SharingStarted.Eagerly, project(catalogs.state.value, worker.state.value, loadState.value))

    private fun project(data: ProviderCatalogData, worker: ProviderWorkState, load: Loadable<Result<Unit, String>>): ProviderState {
        if (!worker.available) return Readiness.NotSetUp
        val catalog = data.catalog
        val failure = ((load as? Loadable.State)?.value as? Result.Failure)?.error
        val error = failure?.takeIf { it.isNotBlank() } ?: failure?.let { "Could not load provider settings." }
        val busy = worker.working || catalog?.refreshing == true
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
        while (true) {
            if (closed.get() || !scope.isActive || !worker.state.value.available) return Result.Failure("Provider settings are closed.")
            if (catalogs.state.value.catalog != null) {
                loadState.value = Loadable.State(Result.Success(Unit))
                return Result.Success(Unit)
            }
            pendingLoad.get()?.let { return it.await() }
            val pending = CompletableDeferred<Result<Unit, String>>(scope.coroutineContext[Job])
            if (!pendingLoad.compareAndSet(null, pending)) {
                pending.cancel()
                continue
            }
            loadState.value = Loadable.IsLoading
            scope.launch {
                try {
                    val result = if (catalogs.state.value.catalog != null) Result.Success(Unit)
                    else captureResult({ it.message ?: "Could not load provider settings." }) { commands.getCatalog() }.flatMap { it }.map { }
                    if (scope.isActive) loadState.value = Loadable.State(result)
                    pendingLoad.compareAndSet(pending, null)
                    pending.complete(result)
                } catch (cancelled: CancellationException) {
                    pendingLoad.compareAndSet(pending, null)
                    pending.cancel(cancelled)
                    throw cancelled
                }
            }
            return pending.await()
        }
    }

    suspend fun load(): Result<Unit, String> = loadCatalog().also { awaitPublished() }
    suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String> =
        commands.signIn(provider, method, interaction).also { awaitPublished() }
    suspend fun connectProvider(provider: String, method: String, draftId: String, interaction: AuthenticationInteraction): Result<Unit, String> =
        commands.signIn(provider, method, interaction, draftId).also { awaitPublished() }
    suspend fun saveProvider(draftId: String): Result<Unit, String> = commands.saveProvider(draftId).also { awaitPublished() }
    suspend fun discardProvider(draftId: String): Result<Unit, String> = commands.discardProvider(draftId).also { awaitPublished() }
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> =
        commands.query(query)
    suspend fun refresh(): Result<Unit, String> = commands.refresh().also { awaitPublished() }
    suspend fun setDefault(model: ModelRef): Result<Unit, String> =
        commands.setDefault(model).also { awaitPublished() }
    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> =
        commands.setModelEffort(model, level).also { awaitPublished() }

    suspend fun selectProviderDefault(provider: String): Result<Unit, String> {
        val source = state.first { source ->
            when (source) {
                is Readiness.Ready -> !source.state.catalog.refreshing
                is Readiness.Partial -> source.state.catalog?.refreshing != true
                Readiness.NotSetUp -> true
                Readiness.Loading -> false
            }
        }
        val catalog = when (source) {
            is Readiness.Ready -> source.state.catalog
            is Readiness.Partial -> source.state.catalog
            Readiness.Loading, Readiness.NotSetUp -> null
        } ?: return Result.Failure("Could not load provider settings.")
        if (catalog.authenticatedDefaultModel?.provider == provider) return Result.Success(Unit)
        val choices = query(ProviderQuery(scope = "all")).getOrElse { return Result.Failure(it) }
        val model = choices.models.firstOrNull { it.provider == provider }
            ?: return Result.Failure(choices.refreshError ?: "This provider has no available models supporting images.")
        return setDefault(model.ref)
    }

    fun setUiVisible(visible: Boolean) = worker.setUiVisible(visible)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        pendingLoad.get()?.cancel()
        worker.close()
        scope.launch { state.first { it == Readiness.NotSetUp }; scope.cancel() }
    }
}
