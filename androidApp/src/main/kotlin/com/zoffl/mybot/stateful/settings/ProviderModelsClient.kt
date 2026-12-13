package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private sealed interface CatalogLoad {
    data object Idle : CatalogLoad
    class Loading(val completion: CompletableDeferred<Result<Unit, String>>) : CatalogLoad
    data object Loaded : CatalogLoad
    data class Failed(val error: String) : CatalogLoad
    data object Closed : CatalogLoad
}

private data class CachedProviderQuery(val context: ProviderContext, val query: ProviderQuery, val catalog: ProviderCatalog)

private data class CatalogState(
    val catalog: ProviderCatalog? = null,
    val sourceId: String? = null,
    val version: Long = 0L,
    val queries: List<CachedProviderQuery> = emptyList(),
    val load: CatalogLoad = CatalogLoad.Idle,
    val gatewayWorking: Boolean = false,
    val available: Boolean = true,
    val localOperations: Int = 0,
    val sequence: Long = 0L,
)

class ProviderModelsClient(
    private val gateway: ProviderGateway,
    ioDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val internalState = MutableStateFlow(CatalogState())
    val state: StateFlow<ProviderState> = internalState.map(::project)
        .stateIn(scope, SharingStarted.Eagerly, project(internalState.value))

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect { event ->
                internalState.update { current -> applyGatewayEvent(current, event) }
            }
        }
    }

    private fun sameCatalogContent(first: ProviderCatalog?, second: ProviderCatalog): Boolean =
        first?.copy(refreshing = false, refreshError = null) == second.copy(refreshing = false, refreshError = null)

    private fun applyGatewayEvent(current: CatalogState, event: ProviderGatewayEvent): CatalogState = when (event) {
        is ProviderGatewayEvent.Connected -> current.copy(
            sourceId = event.sourceId,
            sequence = maxOf(current.sequence, event.sequence),
        )
        is ProviderGatewayEvent.Catalog -> current.copy(
            catalog = event.value,
            version = current.version + 1,
            queries = if (sameCatalogContent(current.catalog, event.value)) current.queries else emptyList(),
            sequence = maxOf(current.sequence, event.sequence),
        )
        is ProviderGatewayEvent.CatalogReply -> {
            val sequence = maxOf(current.sequence, event.sequence)
            if (current.sourceId != event.sourceId) current.copy(sequence = sequence)
            else current.copy(
                catalog = event.value,
                queries = if (sameCatalogContent(current.catalog, event.value)) current.queries else emptyList(),
                sequence = sequence,
            )
        }
        is ProviderGatewayEvent.Disconnected -> {
            val catalog = current.catalog
            current.copy(
                sourceId = null,
                catalog = catalog?.copy(
                    refreshing = false,
                    refreshError = if (catalog.refreshing) event.message else catalog.refreshError,
                    connectedDraftId = null,
                ),
                sequence = maxOf(current.sequence, event.sequence),
            )
        }
        is ProviderGatewayEvent.Work -> current.copy(
            gatewayWorking = event.working,
            available = event.available,
            sequence = maxOf(current.sequence, event.sequence),
        )
        is ProviderGatewayEvent.LoginStarted -> current.copy(sequence = maxOf(current.sequence, event.sequence))
        is ProviderGatewayEvent.Authentication -> current.copy(sequence = maxOf(current.sequence, event.sequence))
    }

    private fun project(current: CatalogState): ProviderState {
        if (!current.available || current.load == CatalogLoad.Closed) return Readiness.NotSetUp
        val catalog = current.catalog
        val failure = (current.load as? CatalogLoad.Failed)?.error
        val error = failure?.takeIf { it.isNotBlank() } ?: failure?.let { "Could not load provider settings." }
        val busy = current.gatewayWorking || current.localOperations > 0 || catalog?.refreshing == true
        val defaultModel = catalog?.availableDefaultModel()
        return when {
            catalog != null && defaultModel != null -> Readiness.Ready(ProviderSessionState(catalog, defaultModel, busy))
            catalog != null || error != null -> Readiness.Partial(ProviderSetupState(catalog, error.takeIf { catalog == null }, busy))
            else -> Readiness.Loading
        }
    }

    private suspend fun awaitPublished() {
        val target = gateway.eventSequence()
        if (target > 0L) internalState.first { it.sequence >= target || !it.available || it.load == CatalogLoad.Closed }
        state.first { it == project(internalState.value) }
    }

    private suspend fun execute(operation: ProviderOperation): Result<Unit, String> =
        gateway.execute(operation).map { }.also { awaitPublished() }

    private fun reuseCachedQuery(context: ProviderContext, query: ProviderQuery): ProviderCatalog? {
        val previous = internalState.getAndUpdate { current ->
            val cached = current.queries.firstOrNull { it.context == context && it.query == query } ?: return@getAndUpdate current
            current.copy(queries = current.queries.filterNot { it == cached } + cached)
        }
        val cached = previous.queries.firstOrNull { it.context == context && it.query == query } ?: return null
        return cached.catalog.copy(
            refreshing = previous.catalog?.refreshing == true,
            refreshError = previous.catalog?.refreshError,
        )
    }

    private fun cacheQuery(context: ProviderContext, query: ProviderQuery, catalog: ProviderCatalog, version: Long) {
        internalState.update { current ->
            if (current.version != version) current
            else current.copy(queries = (current.queries.filterNot { it.context == context && it.query == query } + CachedProviderQuery(context, query, catalog)).takeLast(32))
        }
    }

    private suspend fun loadCatalog(): Result<Unit, String> {
        while (true) {
            val current = internalState.value
            if (current.load == CatalogLoad.Closed || !scope.isActive || !current.available) return Result.Failure("Provider settings are closed.")
            if (current.catalog != null) return Result.Success(Unit)
            if (current.load is CatalogLoad.Loading) return current.load.completion.await()
            val pending = CatalogLoad.Loading(CompletableDeferred(scope.coroutineContext[Job]))
            if (!internalState.compareAndSet(current, current.copy(load = pending))) {
                pending.completion.cancel()
                continue
            }
            scope.launch {
                try {
                    val result = if (internalState.value.catalog != null) Result.Success(Unit)
                    else captureResult({ it.message ?: "Could not load provider settings." }) { gateway.execute(ProviderOperation.GetCatalog) }.flatMap { it }.map { }
                    val target = gateway.eventSequence()
                    if (target > 0L) internalState.first { it.sequence >= target || !it.available || it.load == CatalogLoad.Closed }
                    val next = when (result) {
                        is Result.Success -> CatalogLoad.Loaded
                        is Result.Failure -> CatalogLoad.Failed(result.error)
                    }
                    internalState.update { state -> if (state.load === pending) state.copy(load = next) else state }
                    pending.completion.complete(result)
                } catch (cancelled: CancellationException) {
                    internalState.update { state -> if (state.load === pending) state.copy(load = CatalogLoad.Idle) else state }
                    pending.completion.cancel(cancelled)
                    throw cancelled
                }
            }
            return pending.completion.await()
        }
    }

    suspend fun load(): Result<Unit, String> = loadCatalog().also { awaitPublished() }
    suspend fun saveProvider(draftId: String): Result<Unit, String> = execute(ProviderOperation.SaveProvider(draftId))
    suspend fun discardProvider(draftId: String): Result<Unit, String> = execute(ProviderOperation.DiscardProvider(draftId))
    suspend fun refresh(): Result<Unit, String> = execute(ProviderOperation.Refresh)
    suspend fun setDefault(model: ModelRef): Result<Unit, String> = execute(ProviderOperation.SetDefault(model))
    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = execute(ProviderOperation.SetEffort(model, level))

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> {
        internalState.update { it.copy(localOperations = it.localOperations + 1) }
        return try {
            val context = gateway.resolveContext().getOrElse { return Result.Failure(it) }
            reuseCachedQuery(context, query)?.let { return Result.Success(it) }
            val version = internalState.value.version
            val reply = gateway.execute(ProviderOperation.Query(query), context).getOrElse { return Result.Failure(it) }
            if (!reply.stale) cacheQuery(context, query, reply.catalog, version)
            Result.Success(reply.catalog)
        } finally {
            internalState.update { it.copy(localOperations = it.localOperations - 1) }
        }
    }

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
        if (catalog.availableDefaultModel()?.provider == provider) return Result.Success(Unit)
        val choices = query(ProviderQuery(scope = "all")).getOrElse { return Result.Failure(it) }
        val model = choices.models.firstOrNull { it.provider == provider }
            ?: return Result.Failure(choices.refreshError ?: "This provider has no available models supporting images.")
        return setDefault(model.ref)
    }

    fun close() {
        val previous = internalState.getAndUpdate { it.copy(load = CatalogLoad.Closed) }.load
        if (previous == CatalogLoad.Closed) return
        if (previous is CatalogLoad.Loading) previous.completion.cancel()
        gateway.close()
        scope.launch { state.first { it == Readiness.NotSetUp }; scope.cancel() }
    }
}
