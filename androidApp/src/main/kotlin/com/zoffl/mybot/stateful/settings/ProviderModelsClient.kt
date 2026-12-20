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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class ProviderModelsClient(
    private val coordinator: ProviderSessionCoordinator,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val stateScope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private class ActiveLoad(val job: Job) {
        @Volatile var result: Result<Unit, String>? = null
        @Volatile var cancelled: CancellationException? = null
    }

    private val lock = Any()
    private var activeLoad: ActiveLoad? = null
    private val stateful: Stateful<ProviderState> = stateful(
        scope = stateScope,
        initial = project(coordinator.state.value),
        reduce = { current -> project(current) },
        combined = coordinator.state,
    )
    val state: StateFlow<ProviderState> = stateful.state

    private fun syncState() {
        val current = coordinator.state.value
        stateful.update { project(current) }
    }

    private fun project(coord: ProviderCoordinatorState): ProviderState {
        if (!coord.available) return Readiness.NotSetUp
        val catalog = coord.catalog
        val loadError = if (catalog != null) null else coord.loadError
        val error = loadError?.takeIf { it.isNotBlank() } ?: loadError?.let { "Could not load provider settings." }
        val busy = coord.working || catalog?.refreshing == true
        val defaultModel = catalog?.availableDefaultModel()
        return when {
            catalog != null && defaultModel != null -> Readiness.Ready(ProviderSessionState(catalog, defaultModel, busy))
            catalog != null || error != null -> Readiness.Partial(ProviderSetupState(catalog, error.takeIf { catalog == null }, busy))
            else -> Readiness.Loading
        }
    }

    suspend fun load(): Result<Unit, String> {
        val pending = synchronized(lock) {
            val current = coordinator.state.value
            if (!current.available) return Result.Failure("Provider settings are closed.")
            if (current.catalog != null) return Result.Success(Unit)
            activeLoad?.takeIf { it.job.isActive }?.let { return@synchronized it }
            lateinit var load: ActiveLoad
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = captureResult({ it.message ?: "Could not load provider settings." }) {
                        coordinator.getCatalog()
                    }.flatMap { it }.map { }
                    coordinator.recordLoadResult(result)
                    load.result = result
                } catch (cancelled: CancellationException) {
                    load.cancelled = cancelled
                    throw cancelled
                } finally {
                    synchronized(lock) {
                        if (activeLoad === load) activeLoad = null
                    }
                    syncState()
                }
            }
            load = ActiveLoad(job)
            activeLoad = load
            load
        }
        pending.job.start()
        return try {
            coroutineScope {
                pending.job.join()
                if (coordinator.state.value.available) {
                    pending.cancelled?.let { cause ->
                        cancel(cause)
                        ensureActive()
                    }
                }
            }
            syncState()
            if (!coordinator.state.value.available) Result.Failure("Provider settings are closed.")
            else pending.result ?: Result.Failure("Provider settings are closed.")
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            syncState()
            if (!coordinator.state.value.available) Result.Failure("Provider settings are closed.")
            else throw cancelled
        }
    }

    suspend fun saveProvider(draftId: String): Result<Unit, String> = try {
        coordinator.saveProvider(draftId).map { }
    } finally {
        syncState()
    }

    suspend fun discardProvider(draftId: String): Result<Unit, String> = try {
        coordinator.discardProvider(draftId).map { }
    } finally {
        syncState()
    }

    suspend fun refresh(): Result<Unit, String> = try {
        coordinator.refreshCatalog().map { }
    } finally {
        syncState()
    }

    suspend fun setDefault(model: ModelRef): Result<Unit, String> = try {
        coordinator.setDefault(model).map { }
    } finally {
        syncState()
    }

    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = try {
        coordinator.setEffort(model, level).map { }
    } finally {
        syncState()
    }

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = try {
        coordinator.query(query)
    } finally {
        syncState()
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
        val catalog = source.catalog() ?: return Result.Failure("Could not load provider settings.")
        if (catalog.availableDefaultModel()?.provider == provider) return Result.Success(Unit)
        val choices = query(ProviderQuery(scope = "all")).getOrElse { return Result.Failure(it) }
        val model = choices.models.firstOrNull { it.provider == provider }
            ?: return Result.Failure(choices.refreshError ?: "This provider has no available models supporting images.")
        return setDefault(modelRefOf(model))
    }

    fun close() {
        val wasAvailable = coordinator.state.value.available
        coordinator.beginClose()
        syncState()
        stateScope.cancel()
        if (!wasAvailable) return
        scope.launch {
            try {
                coordinator.close()
            } finally {
                scope.cancel()
            }
        }
    }
}
