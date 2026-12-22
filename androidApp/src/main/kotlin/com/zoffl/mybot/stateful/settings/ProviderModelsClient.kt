package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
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
        return if (catalog != null) projectWithCatalog(catalog, coord.working)
        else projectWithoutCatalog(coord.loadError, coord.working)
    }

    private fun projectWithCatalog(catalog: ProviderCatalog, working: Boolean): ProviderState {
        val busy = working || catalog.refreshing
        val defaultModel = catalog.availableDefaultModel()
        return if (defaultModel != null) Readiness.Ready(ProviderSessionState(catalog, defaultModel, busy))
        else Readiness.Partial(ProviderSetupState(catalog, null, busy))
    }

    private fun projectWithoutCatalog(loadError: String?, working: Boolean): ProviderState {
        val error = normalizeLoadError(loadError)
        return if (error != null) Readiness.Partial(ProviderSetupState(null, error, working))
        else Readiness.Loading
    }

    private fun normalizeLoadError(loadError: String?): UiText? {
        if (loadError == null) return null
        return if (loadError.isNotBlank()) UiText.Literal(loadError) else UiText.Resource(R.string.provider_selection_error_load)
    }

    suspend fun load(): Result<Unit, String> {
        val pending = acquireActiveLoad().getOrElse { return Result.Failure(it) } ?: return Result.Success(Unit)
        pending.job.start()
        return awaitActiveLoad(pending)
    }

    private fun acquireActiveLoad(): Result<ActiveLoad?, String> = synchronized(lock) {
        val current = coordinator.state.value
        if (!current.available) return Result.Failure("Provider settings are closed.")
        if (current.catalog != null) return Result.Success(null)
        Result.Success(getOrCreateActiveLoad())
    }

    private fun getOrCreateActiveLoad(): ActiveLoad {
        val existing = activeLoad
        if (existing != null && existing.job.isActive) return existing
        lateinit var load: ActiveLoad
        val job = scope.launch(start = CoroutineStart.LAZY) { executeCatalogLoad(load) }
        load = ActiveLoad(job)
        activeLoad = load
        return load
    }

    private suspend fun executeCatalogLoad(load: ActiveLoad) {
        try {
            val result = fetchCatalogResult()
            coordinator.recordLoadResult(result)
            load.result = result
        } catch (cancelled: CancellationException) {
            load.cancelled = cancelled
            throw cancelled
        } finally {
            clearActiveLoad(load)
        }
    }

    private suspend fun fetchCatalogResult(): Result<Unit, String> =
        captureResult(::loadErrorMessage) { coordinator.getCatalog() }.flatMap(::discardCatalogValue)

    private fun loadErrorMessage(error: Exception): String =
        error.message.orEmpty()

    private fun discardCatalogValue(result: Result<ProviderCatalog, String>): Result<Unit, String> =
        result.map { }

    private fun clearActiveLoad(load: ActiveLoad) {
        synchronized(lock) {
            if (activeLoad === load) activeLoad = null
        }
        syncState()
    }

    private suspend fun awaitActiveLoad(pending: ActiveLoad): Result<Unit, String> = try {
        joinActiveLoad(pending)
        syncState()
        resolveLoadOutcome(pending)
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        syncState()
        if (!coordinator.state.value.available) Result.Failure("Provider settings are closed.")
        else throw cancelled
    }

    private suspend fun joinActiveLoad(pending: ActiveLoad) {
        coroutineScope {
            pending.job.join()
            val cause = pending.cancelled
            if (coordinator.state.value.available && cause != null) {
                cancel(cause)
                ensureActive()
            }
        }
    }

    private fun resolveLoadOutcome(pending: ActiveLoad): Result<Unit, String> {
        if (!coordinator.state.value.available) return Result.Failure("Provider settings are closed.")
        return pending.result ?: Result.Failure("Provider settings are closed.")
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

    suspend fun selectProviderDefault(provider: String): Result<Unit, UiText> {
        val source = state.first { isCatalogSettled(it) }
        val catalog = source.catalog() ?: return Result.Failure(UiText.Resource(R.string.provider_selection_error_load))
        if (catalog.availableDefaultModel()?.provider == provider) return Result.Success(Unit)
        return pickAndSetProviderDefault(provider)
    }

    private fun isCatalogSettled(source: ProviderState): Boolean {
        if (source is Readiness.Loading) return false
        return source.catalog()?.refreshing != true
    }

    private suspend fun pickAndSetProviderDefault(provider: String): Result<Unit, UiText> {
        val choices = query(ProviderQuery(scope = "all")).getOrElse { return Result.Failure(UiText.Literal(it)) }
        val model = findProviderModel(choices, provider).getOrElse { return Result.Failure(it) }
        return setDefault(model).fold(
            onSuccess = { Result.Success(Unit) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }

    private fun findProviderModel(choices: ProviderCatalog, provider: String): Result<ModelRef, UiText> {
        val model = choices.models.firstOrNull { it.provider == provider }
            ?: return Result.Failure(missingProviderModelError(choices))
        return Result.Success(modelRefOf(model))
    }

    private fun missingProviderModelError(choices: ProviderCatalog): UiText =
        choices.refreshError?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_editor_error_no_image_models)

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
