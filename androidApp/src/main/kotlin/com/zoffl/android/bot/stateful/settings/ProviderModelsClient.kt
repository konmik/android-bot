package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.map
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private fun projectProviderState(coord: ProviderCoordinatorState): ProviderState = when (coord) {
    ProviderCoordinatorState.Closed -> Readiness.NotSetUp
    is ProviderCoordinatorState.Active -> projectActiveCoordinator(coord)
}

private fun projectActiveCoordinator(coord: ProviderCoordinatorState.Active): ProviderState = when (val content = coord.content) {
    is ProviderCoordinatorCatalog.Loaded -> projectLoadedCoordinator(content.catalog, coord.working)
    is ProviderCoordinatorCatalog.Unloaded -> projectUnloadedCoordinator(content.error, coord.working)
}

private fun projectLoadedCoordinator(catalog: ProviderCatalog, working: Boolean): ProviderState {
    val busy = working || catalog.refreshing
    val defaultModel = catalog.availableDefaultModel()
    return if (defaultModel != null) Readiness.Ready(ProviderSessionState(catalog, defaultModel, busy))
    else Readiness.Partial(ProviderSetupState.NeedsDefault(catalog, busy))
}

private fun projectUnloadedCoordinator(loadError: String?, working: Boolean): ProviderState {
    if (loadError == null) return Readiness.Loading
    val error = if (loadError.isNotBlank()) UiText.Literal(loadError) else UiText.Resource(R.string.provider_selection_error_load)
    return Readiness.Partial(ProviderSetupState.Failed(error, working))
}

class ProviderModelsClient(
    private val coordinator: ProviderSessionCoordinator,
) {
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class DerivedProviderStateFlow : StateFlow<ProviderState> {
        override val value: ProviderState
            get() = projectProviderState(coordinator.state.value)

        override val replayCache: List<ProviderState>
            get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<ProviderState>): Nothing {
            coordinator.state.map(::projectProviderState).distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    val state: StateFlow<ProviderState> = DerivedProviderStateFlow()

    suspend fun load(): Result<Unit, String> = coordinator.load()

    suspend fun saveProvider(draftId: String): Result<Unit, String> = coordinator.saveProvider(draftId).map { }

    suspend fun discardProvider(draftId: String): Result<Unit, String> = coordinator.discardProvider(draftId).map { }

    suspend fun removeProvider(provider: String): Result<Unit, String> = coordinator.removeProvider(provider).map { }

    suspend fun refresh(): Result<Unit, String> = coordinator.refreshCatalog().map { }

    suspend fun setDefault(model: ModelRef): Result<Unit, String> = coordinator.setDefault(model).map { }

    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = coordinator.setEffort(model, level).map { }

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = coordinator.query(query)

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

    fun close() = coordinator.close()
}
