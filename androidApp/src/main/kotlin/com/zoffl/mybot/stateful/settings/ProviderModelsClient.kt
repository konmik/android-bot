package com.zoffl.mybot.stateful.settings

import android.util.Log
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private data class CachedProviderQuery(val context: ProviderContext, val query: ProviderQuery, val catalog: ProviderCatalog)

private data class ClientSnapshot(
    val coord: ProviderCoordinatorState = ProviderCoordinatorState(),
    val loadError: String? = null,
    val closed: Boolean = false,
    val localOperations: Int = 0,
    val cachedVersion: Long = 0L,
    val queries: List<CachedProviderQuery> = emptyList(),
)

class ProviderModelsClient(
    private val coordinator: ProviderSessionCoordinator,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val lock = Any()
    private var snapshot = ClientSnapshot(coord = coordinator.state.value)
    private var activeLoad: Deferred<Result<Unit, String>>? = null
    private val stateful: Stateful<ProviderState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = project(snapshot),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProviderState> = stateful.state
    private val observerJob: Job

    init {
        observerJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            coordinator.state.collect { coord ->
                updateSnapshot { current ->
                    val contentChanged = current.coord.catalog?.copy(refreshing = false, refreshError = null) !=
                        coord.catalog?.copy(refreshing = false, refreshError = null)
                    current.copy(
                        coord = coord,
                        loadError = if (coord.catalog != null) null else current.loadError,
                        cachedVersion = coord.catalogVersion,
                        queries = if (contentChanged) emptyList() else current.queries,
                    )
                }
            }
        }
    }

    private fun updateSnapshot(transform: (ClientSnapshot) -> ClientSnapshot): ClientSnapshot {
        val next = synchronized(lock) {
            val updated = transform(snapshot)
            snapshot = updated
            updated
        }
        stateful.update { project(next) }
        return next
    }

    private fun project(current: ClientSnapshot): ProviderState {
        if (current.closed || !current.coord.available) return Readiness.NotSetUp
        val catalog = current.coord.catalog
        val error = current.loadError?.takeIf { it.isNotBlank() } ?: current.loadError?.let { "Could not load provider settings." }
        val busy = current.coord.working || current.localOperations > 0 || catalog?.refreshing == true
        val defaultModel = catalog?.availableDefaultModel()
        return when {
            catalog != null && defaultModel != null -> Readiness.Ready(ProviderSessionState(catalog, defaultModel, busy))
            catalog != null || error != null -> Readiness.Partial(ProviderSetupState(catalog, error.takeIf { catalog == null }, busy))
            else -> Readiness.Loading
        }
    }

    suspend fun load(): Result<Unit, String> {
        val deferred = synchronized(lock) {
            if (snapshot.closed || !snapshot.coord.available) return Result.Failure("Provider settings are closed.")
            if (snapshot.coord.catalog != null) return Result.Success(Unit)
            activeLoad?.takeIf { it.isActive }?.let { return@synchronized it }
            scope.async {
                val result = captureResult({ it.message ?: "Could not load provider settings." }) {
                    coordinator.getCatalog()
                }.flatMap { it }.map { }
                synchronized(lock) { activeLoad = null }
                updateSnapshot { current ->
                    when (result) {
                        is Result.Success -> current.copy(loadError = null)
                        is Result.Failure -> current.copy(loadError = if (current.coord.catalog == null) result.error else null)
                    }
                }
                result
            }.also { activeLoad = it }
        }
        return try {
            val res = deferred.await()
            if (synchronized(lock) { snapshot.closed || !snapshot.coord.available }) Result.Failure("Provider settings are closed.")
            else res
        } catch (cancelled: CancellationException) {
            if (synchronized(lock) { snapshot.closed || !snapshot.coord.available }) Result.Failure("Provider settings are closed.")
            else throw cancelled
        }
    }

    suspend fun saveProvider(draftId: String): Result<Unit, String> = coordinator.saveProvider(draftId).map { }
    suspend fun discardProvider(draftId: String): Result<Unit, String> = coordinator.discardProvider(draftId).map { }
    suspend fun refresh(): Result<Unit, String> = coordinator.refreshCatalog().map { }
    suspend fun setDefault(model: ModelRef): Result<Unit, String> = coordinator.setDefault(model).map { }
    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = coordinator.setEffort(model, level).map { }

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> {
        val closed = synchronized(lock) { snapshot.closed || !snapshot.coord.available }
        if (closed) return Result.Failure("Provider settings are closed.")
        updateSnapshot { it.copy(localOperations = it.localOperations + 1) }
        return try {
            val context = coordinator.resolveContext().getOrElse { return Result.Failure(it) }
            reuseCachedQuery(context, query)?.let { return Result.Success(it) }
            val reply = coordinator.queryCatalog(context, query).getOrElse { return Result.Failure(it) }
            if (!reply.stale) cacheQuery(context, query, reply.catalog, reply.catalogVersion)
            Result.Success(reply.catalog)
        } finally {
            updateSnapshot { it.copy(localOperations = (it.localOperations - 1).coerceAtLeast(0)) }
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
        return setDefault(modelRefOf(model))
    }

    fun close() {
        val alreadyClosed = synchronized(lock) { snapshot.closed }
        if (alreadyClosed) return
        updateSnapshot { it.copy(closed = true) }
        coordinator.beginClose()
        observerJob.cancel()
        scope.launch { coordinator.close() }
    }

    private fun reuseCachedQuery(context: ProviderContext, query: ProviderQuery): ProviderCatalog? = synchronized(lock) {
        val cached = snapshot.queries.firstOrNull { it.context == context && it.query == query } ?: return@synchronized null
        snapshot = snapshot.copy(queries = snapshot.queries.filterNot { it == cached } + cached)
        val projected = when (val current = state.value) {
            is Readiness.Ready -> current.state.catalog
            is Readiness.Partial -> current.state.catalog
            else -> snapshot.coord.catalog
        }
        cached.catalog.copy(
            refreshing = projected?.refreshing == true,
            refreshError = projected?.refreshError,
        )
    }

    private fun cacheQuery(context: ProviderContext, query: ProviderQuery, catalog: ProviderCatalog, version: Long) {
        synchronized(lock) {
            if (snapshot.cachedVersion != version) return
            val next = (snapshot.queries.filterNot { it.context == context && it.query == query } +
                CachedProviderQuery(context, query, catalog)).takeLast(32)
            snapshot = snapshot.copy(queries = next)
        }
    }
}
