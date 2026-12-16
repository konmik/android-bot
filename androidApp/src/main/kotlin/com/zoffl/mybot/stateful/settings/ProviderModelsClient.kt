package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ProviderModelsClient(
    private val coordinator: ProviderSessionCoordinator,
    private val store: ProviderModelsStore,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val lock = Any()
    private var activeLoad: Deferred<Result<Unit, String>>? = null
    private val stateful: Stateful<ProviderState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = project(store.state.value),
        reduce = { current -> project(current) },
        combined = store.state,
    )
    val state: StateFlow<ProviderState> = stateful.state

    private fun syncState() {
        val current = store.state.value
        stateful.update { project(current) }
    }

    private fun syncFromCoordinator() {
        store.syncCoordinator(coordinator.state.value)
        syncState()
    }

    private fun project(current: ProviderModelsStoreState): ProviderState {
        if (current.closed || !current.coord.available) return Readiness.NotSetUp
        val catalog = current.coord.catalog
        val loadError = if (catalog != null) null else current.loadError
        val error = loadError?.takeIf { it.isNotBlank() } ?: loadError?.let { "Could not load provider settings." }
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
            store.syncCoordinator(coordinator.state.value)
            val current = store.state.value
            if (current.closed || !current.coord.available) return Result.Failure("Provider settings are closed.")
            if (current.coord.catalog != null) return Result.Success(Unit)
            activeLoad?.takeIf { it.isActive }?.let { return@synchronized it }
            store.beginLocalOperation()
            syncState()
            scope.async {
                try {
                    val result = captureResult({ it.message ?: "Could not load provider settings." }) {
                        coordinator.getCatalog()
                    }.flatMap { it }.map { }
                    store.recordLoadResult(coordinator.state.value, result)
                    result
                } finally {
                    synchronized(lock) { activeLoad = null }
                    store.syncCoordinator(coordinator.state.value)
                    store.endLocalOperation()
                    syncState()
                }
            }.also { activeLoad = it }
        }
        return try {
            val res = deferred.await()
            store.syncCoordinator(coordinator.state.value)
            syncState()
            val after = store.state.value
            if (after.closed || !after.coord.available) Result.Failure("Provider settings are closed.")
            else res
        } catch (cancelled: CancellationException) {
            store.syncCoordinator(coordinator.state.value)
            syncState()
            val after = store.state.value
            if (after.closed || !after.coord.available) Result.Failure("Provider settings are closed.")
            else throw cancelled
        }
    }

    suspend fun saveProvider(draftId: String): Result<Unit, String> = try {
        coordinator.saveProvider(draftId).map { }
    } finally {
        syncFromCoordinator()
    }

    suspend fun discardProvider(draftId: String): Result<Unit, String> = try {
        coordinator.discardProvider(draftId).map { }
    } finally {
        syncFromCoordinator()
    }

    suspend fun refresh(): Result<Unit, String> = try {
        coordinator.refreshCatalog().map { }
    } finally {
        syncFromCoordinator()
    }

    suspend fun setDefault(model: ModelRef): Result<Unit, String> = try {
        coordinator.setDefault(model).map { }
    } finally {
        syncFromCoordinator()
    }

    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = try {
        coordinator.setEffort(model, level).map { }
    } finally {
        syncFromCoordinator()
    }

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> {
        store.syncCoordinator(coordinator.state.value)
        val current = store.state.value
        if (current.closed || !current.coord.available) return Result.Failure("Provider settings are closed.")
        store.beginLocalOperation()
        syncState()
        return try {
            val context = coordinator.resolveContext().getOrElse { return Result.Failure(it) }
            store.syncCoordinator(coordinator.state.value)
            val projected = when (val visible = state.value) {
                is Readiness.Ready -> visible.state.catalog
                is Readiness.Partial -> visible.state.catalog
                else -> store.state.value.coord.catalog
            }
            store.reuseCachedQuery(context, query, projected)?.let { return Result.Success(it) }
            val reply = coordinator.queryCatalog(context, query).getOrElse { return Result.Failure(it) }
            store.syncCoordinator(coordinator.state.value)
            if (!reply.stale) store.cacheQuery(context, query, reply.catalog, reply.catalogVersion)
            Result.Success(reply.catalog)
        } finally {
            store.syncCoordinator(coordinator.state.value)
            store.endLocalOperation()
            syncState()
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
        if (!store.markClosed()) return
        syncState()
        coordinator.beginClose()
        scope.launch { coordinator.close() }
    }
}
