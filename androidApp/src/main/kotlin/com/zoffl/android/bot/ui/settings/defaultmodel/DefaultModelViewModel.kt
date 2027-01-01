package com.zoffl.android.bot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.ModelSelected
import com.zoffl.android.bot.analytics.SetupAppEvent
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.canonicalCatalog
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.stateful.settings.isCatalogRefreshing
import com.zoffl.android.bot.stateful.settings.setupError
import com.zoffl.android.bot.util.LatestJobRunner
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

data class DefaultModelChoice(
    val ref: ModelRef,
    val name: String,
    val selected: Boolean,
)

enum class DefaultModelScope {
    All,
    Scoped,
}

sealed interface DefaultModelUiState {
    data object Loading : DefaultModelUiState

    data class Loaded(
        val scope: DefaultModelScope? = null,
        val models: List<DefaultModelChoice> = emptyList(),
        val diagnostics: List<String> = emptyList(),
        val refreshError: UiText? = null,
        val error: UiText? = null,
        val reloading: Boolean = false,
    ) : DefaultModelUiState

    data class Failed(val error: UiText) : DefaultModelUiState
}

private data class DefaultModelSaveClaim(
    val token: Long,
    val generation: Long,
)

private data class DefaultModelInternals(
    val search: String = "",
    val scope: DefaultModelScope? = null,
    val generation: Long = 1L,
    val queryCatalog: ProviderCatalog? = null,
    val queryCanonical: ProviderCatalog? = null,
    val querying: Boolean = true,
    val queryError: UiText? = null,
    val saving: Boolean = false,
    val saveToken: Long = 0L,
    val saveError: UiText? = null,
)

private fun parseModelScope(value: String): DefaultModelScope = when (value) {
    "all" -> DefaultModelScope.All
    else -> DefaultModelScope.Scoped
}

private fun DefaultModelScope.toWireValue(): String = when (this) {
    DefaultModelScope.All -> "all"
    DefaultModelScope.Scoped -> "scoped"
}

private fun effectiveModelScope(internals: DefaultModelInternals): DefaultModelScope? =
    internals.scope ?: internals.queryCatalog?.scope?.let(::parseModelScope)

private fun selectedModelScope(queryCatalog: ProviderCatalog, internals: DefaultModelInternals): DefaultModelScope? {
    if (!queryCatalog.hasScopes) return null
    return effectiveModelScope(internals) ?: parseModelScope(queryCatalog.scope)
}

private fun isModelListReloading(
    internals: DefaultModelInternals,
    providerState: ProviderState,
): Boolean = internals.querying ||
    internals.queryCanonical != providerState.canonicalCatalog() ||
    providerState is Readiness.Loading ||
    providerState.isCatalogRefreshing()

private fun buildModelChoices(queryCatalog: ProviderCatalog, defaultModel: ModelRef?): List<DefaultModelChoice> =
    queryCatalog.models.map { choice ->
        val ref = modelRefOf(choice)
        DefaultModelChoice(ref = ref, name = choice.name, selected = ref == defaultModel)
    }

private fun loadedErrorText(internals: DefaultModelInternals, selectionError: String?): UiText? =
    internals.saveError ?: internals.queryError ?: selectionError?.let(UiText::Literal)

private fun projectLoadedState(
    canonical: ProviderCatalog?,
    queryCatalog: ProviderCatalog,
    internals: DefaultModelInternals,
    providerState: ProviderState,
): DefaultModelUiState.Loaded {
    val activeCatalog = canonical ?: queryCatalog
    return DefaultModelUiState.Loaded(
        scope = selectedModelScope(queryCatalog, internals),
        models = buildModelChoices(queryCatalog, activeCatalog.defaultModel),
        diagnostics = queryCatalog.diagnostics,
        refreshError = activeCatalog.refreshError?.let(UiText::Literal),
        error = loadedErrorText(internals, activeCatalog.selectionError),
        reloading = isModelListReloading(internals, providerState),
    )
}

private fun projectDefaultModelState(
    internals: DefaultModelInternals,
    providerState: ProviderState,
): DefaultModelUiState {
    if (providerState is Readiness.NotSetUp) {
        return DefaultModelUiState.Failed(internals.queryError ?: UiText.Resource(R.string.default_model_error_load))
    }
    val canonical = providerState.catalog()
    val queryCatalog = internals.queryCatalog
    if (queryCatalog != null) return projectLoadedState(canonical, queryCatalog, internals, providerState)
    return projectUnloadedDefaultModelState(internals, canonical, providerState)
}

private fun projectUnloadedDefaultModelState(
    internals: DefaultModelInternals,
    canonical: ProviderCatalog?,
    providerState: ProviderState,
): DefaultModelUiState {
    if (internals.querying && internals.queryError == null) return DefaultModelUiState.Loading
    val failure = resolveUnloadedFailure(internals, canonical, providerState)
    return if (failure != null) DefaultModelUiState.Failed(failure) else DefaultModelUiState.Loading
}

private fun resolveUnloadedFailure(
    internals: DefaultModelInternals,
    canonical: ProviderCatalog?,
    providerState: ProviderState,
): UiText? = internals.queryError ?: canonical?.refreshError?.let(UiText::Literal) ?: providerState.setupError()

private fun applyQueryResult(
    current: DefaultModelInternals,
    requestGeneration: Long,
    canonical: ProviderCatalog?,
    result: Result<ProviderCatalog, UiText>,
): DefaultModelInternals {
    if (current.generation != requestGeneration) return current
    return when (result) {
        is Result.Success -> current.copy(
            scope = if (!result.value.hasScopes) null
            else if (current.scope != null) parseModelScope(result.value.scope)
            else null,
            queryCatalog = result.value,
            queryCanonical = canonical,
            querying = false,
            queryError = null,
        )
        is Result.Failure -> current.copy(querying = false, queryError = result.error)
    }
}

private fun clearQuerying(current: DefaultModelInternals, requestGeneration: Long): DefaultModelInternals =
    if (current.generation == requestGeneration && current.querying) current.copy(querying = false) else current

private fun nextScopeAfterSearch(current: DefaultModelInternals): DefaultModelScope? =
    if (current.queryCatalog?.hasScopes == false) null else current.scope

private fun applySearchChange(current: DefaultModelInternals, search: String): DefaultModelInternals =
    if (current.search == search) {
        current.copy(saveError = null)
    } else {
        current.copy(
            search = search,
            scope = nextScopeAfterSearch(current),
            generation = current.generation + 1L,
            querying = true,
            queryError = null,
            saveError = null,
        )
    }

private fun canChangeScope(current: DefaultModelInternals, scope: DefaultModelScope): Boolean =
    current.queryCatalog?.hasScopes != false && effectiveModelScope(current) != scope

private fun applyScopeChange(current: DefaultModelInternals, scope: DefaultModelScope): DefaultModelInternals = when {
    current.queryCatalog?.hasScopes == false -> current
    effectiveModelScope(current) == scope -> current.copy(saveError = null)
    else -> current.copy(
        scope = scope,
        generation = current.generation + 1L,
        querying = true,
        queryError = null,
        saveError = null,
    )
}

private fun applyCanonicalChange(
    current: DefaultModelInternals,
    nextCanonical: ProviderCatalog?,
): DefaultModelInternals = current.copy(
    scope = if (nextCanonical?.hasScopes == false) null else current.scope,
    generation = current.generation + 1L,
    querying = true,
    queryError = null,
    saveError = null,
)

private fun selectErrorText(message: String): UiText =
    if (message.isBlank()) UiText.Resource(R.string.default_model_error_load) else UiText.Literal(message)

class DefaultModelViewModel(
    private val session: ProviderModelsClient,
    private val analytics: AppAnalytics,
) : ViewModel() {
    private val internals = MutableStateFlow(DefaultModelInternals())
    private val queryRunner = LatestJobRunner(viewModelScope)
    val state: StateFlow<DefaultModelUiState> = combine(internals, session.state, ::projectDefaultModelState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, projectDefaultModelState(internals.value, session.state.value))

    init {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            captureResult({ it.message ?: "Could not refresh models." }) {
                session.refresh()
            }.flatMap { it }.handleFailure { }
        }
        val initial = internals.value
        launchQuery(initial.generation, initial.search, initial.scope, session.state.value.canonicalCatalog())
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.state
                .map { it.canonicalCatalog() }
                .distinctUntilChanged()
                .drop(1)
                .collect { nextCanonical ->
                    val updated = internals.updateAndGet { current -> applyCanonicalChange(current, nextCanonical) }
                    launchQuery(updated.generation, updated.search, updated.scope, nextCanonical)
                }
        }
    }

    fun setSearch(search: String) {
        val previous = internals.getAndUpdate { current -> applySearchChange(current, search) }
        if (previous.search != search) {
            launchQuery(
                generation = previous.generation + 1L,
                search = search,
                scope = nextScopeAfterSearch(previous),
                canonical = session.state.value.canonicalCatalog(),
            )
        }
    }

    fun setScope(scope: DefaultModelScope) {
        val previous = internals.getAndUpdate { current -> applyScopeChange(current, scope) }
        if (canChangeScope(previous, scope)) {
            launchQuery(
                generation = previous.generation + 1L,
                search = previous.search,
                scope = scope,
                canonical = session.state.value.canonicalCatalog(),
            )
        }
    }

    suspend fun select(model: ModelRef): Result<Unit, UiText> {
        currentCoroutineContext().ensureActive()
        val claim = claimSelect() ?: return Result.Failure(UiText.Resource(R.string.default_model_error_load))
        val completingSetup = session.state.value !is Readiness.Ready
        return executeSelect(claim, model, completingSetup)
    }

    private fun claimSelect(): DefaultModelSaveClaim? {
        val previous = internals.getAndUpdate { current ->
            if (current.saving) current
            else current.copy(saving = true, saveToken = current.saveToken + 1L, saveError = null)
        }
        if (previous.saving) return null
        return DefaultModelSaveClaim(token = previous.saveToken + 1L, generation = previous.generation)
    }

    private suspend fun executeSelect(
        claim: DefaultModelSaveClaim,
        model: ModelRef,
        completingSetup: Boolean,
    ): Result<Unit, UiText> {
        var outcome: Result<Unit, UiText> = Result.Failure(UiText.Resource(R.string.default_model_error_load))
        var launched = false
        try {
            val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                outcome = runSelect(claim, model, completingSetup)
            }
            job.join()
            if (job.isCancelled) throw CancellationException("Default model update was cancelled.")
            return outcome
        } finally {
            if (!launched) clearSaving(claim.token)
        }
    }

    private suspend fun runSelect(
        claim: DefaultModelSaveClaim,
        model: ModelRef,
        completingSetup: Boolean,
    ): Result<Unit, UiText> = try {
        val result = captureResult({ it.message.orEmpty() }) { session.setDefault(model) }.flatMap { it }
        currentCoroutineContext().ensureActive()
        applySelectResult(claim, model, completingSetup, result)
    } finally {
        clearSaving(claim.token)
    }

    private suspend fun applySelectResult(
        claim: DefaultModelSaveClaim,
        model: ModelRef,
        completingSetup: Boolean,
        result: Result<Unit, String>,
    ): Result<Unit, UiText> = when (result) {
        is Result.Success -> applySelectSuccess(claim, model, completingSetup)
        is Result.Failure -> applySelectFailure(claim, result.error)
    }

    private suspend fun applySelectSuccess(
        claim: DefaultModelSaveClaim,
        model: ModelRef,
        completingSetup: Boolean,
    ): Result<Unit, UiText> {
        val previous = internals.getAndUpdate { current ->
            if (current.saveToken == claim.token) current.copy(saving = false, saveError = null) else current
        }
        if (previous.saveToken == claim.token) logSelectSuccess(model, completingSetup)
        return Result.Success(Unit)
    }

    private suspend fun logSelectSuccess(model: ModelRef, completingSetup: Boolean) {
        if (session.state.value is Readiness.NotSetUp) return
        analytics.log(ModelSelected(model.provider, model.modelId)).handleFailure { log { it } }
        if (completingSetup) analytics.log(SetupAppEvent.ModelSetupCompleted).handleFailure { log { it } }
    }

    private fun applySelectFailure(
        claim: DefaultModelSaveClaim,
        message: String,
    ): Result<Unit, UiText> {
        val error = selectErrorText(message)
        internals.update { current ->
            if (current.saveToken != claim.token) current
            else current.copy(
                saving = false,
                saveError = if (current.generation == claim.generation) error else current.saveError,
            )
        }
        return Result.Failure(error)
    }

    private fun clearSaving(token: Long) {
        internals.update { current ->
            if (current.saveToken == token && current.saving) current.copy(saving = false) else current
        }
    }

    private fun launchQuery(
        generation: Long,
        search: String,
        scope: DefaultModelScope?,
        canonical: ProviderCatalog?,
    ) {
        queryRunner.launch {
            try {
                val query = ProviderQuery(modelSearch = search, scope = scope?.toWireValue())
                val result = executeQuery(query)
                currentCoroutineContext().ensureActive()
                if (result is Result.Failure || session.state.value !is Readiness.NotSetUp) {
                    internals.update { current -> applyQueryResult(current, generation, canonical, result) }
                }
            } catch (cancelled: CancellationException) {
                internals.update { current -> clearQuerying(current, generation) }
                throw cancelled
            }
        }
    }

    private suspend fun executeQuery(query: ProviderQuery): Result<ProviderCatalog, UiText> =
        captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.default_model_error_load) }) {
            session.query(query).fold(
                onSuccess = { Result.Success(it) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }
}
