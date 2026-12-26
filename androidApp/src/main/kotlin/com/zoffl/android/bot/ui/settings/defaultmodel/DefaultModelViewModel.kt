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
import com.zoffl.android.bot.stateful.settings.setupError
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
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

private data class DefaultModelQueryKey(
    val generation: Long,
    val search: String,
    val scope: DefaultModelScope?,
)

private data class DefaultModelInternals(
    val providerState: ProviderState,
    val search: String = "",
    val scope: DefaultModelScope? = null,
    val generation: Long = 1L,
    val queryCatalog: ProviderCatalog? = null,
    val querying: Boolean = true,
    val queryError: UiText? = null,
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

private fun projectLoadedState(
    canonical: ProviderCatalog?,
    queryCatalog: ProviderCatalog,
    internals: DefaultModelInternals,
): DefaultModelUiState.Loaded {
    val activeCatalog = canonical ?: queryCatalog
    return DefaultModelUiState.Loaded(
        scope = selectedModelScope(queryCatalog, internals),
        models = buildModelChoices(queryCatalog, activeCatalog.defaultModel),
        diagnostics = queryCatalog.diagnostics,
        refreshError = activeCatalog.refreshError?.let(UiText::Literal),
        error = loadedErrorText(internals, activeCatalog.selectionError),
        reloading = isModelListReloading(internals.querying, canonical),
    )
}

private fun selectedModelScope(queryCatalog: ProviderCatalog, internals: DefaultModelInternals): DefaultModelScope? {
    if (!queryCatalog.hasScopes) return null
    return effectiveModelScope(internals) ?: parseModelScope(queryCatalog.scope)
}

private fun isModelListReloading(querying: Boolean, canonical: ProviderCatalog?): Boolean =
    querying || canonical?.refreshing == true

private fun buildModelChoices(queryCatalog: ProviderCatalog, defaultModel: ModelRef?): List<DefaultModelChoice> =
    queryCatalog.models.map { choice ->
        val ref = modelRefOf(choice)
        DefaultModelChoice(ref = ref, name = choice.name, selected = ref == defaultModel)
    }

private fun loadedErrorText(internals: DefaultModelInternals, selectionError: String?): UiText? =
    internals.saveError ?: internals.queryError ?: selectionError?.let(UiText::Literal)

private fun projectDefaultModelState(internals: DefaultModelInternals): DefaultModelUiState {
    val canonical = internals.providerState.catalog()
    val queryCatalog = internals.queryCatalog
    if (queryCatalog != null) return projectLoadedState(canonical, queryCatalog, internals)
    if (internals.querying && internals.queryError == null) return DefaultModelUiState.Loading
    val failure = resolveUnloadedFailure(internals, canonical)
    return if (failure != null) DefaultModelUiState.Failed(failure) else DefaultModelUiState.Loading
}

private fun resolveUnloadedFailure(internals: DefaultModelInternals, canonical: ProviderCatalog?): UiText? =
    explicitUnloadedFailure(internals, canonical) ?: notSetUpFailure(internals.providerState)

private fun explicitUnloadedFailure(internals: DefaultModelInternals, canonical: ProviderCatalog?): UiText? =
    internals.queryError ?: canonicalOrSetupFailure(canonical, internals.providerState)

private fun canonicalOrSetupFailure(canonical: ProviderCatalog?, providerState: ProviderState): UiText? =
    canonical?.refreshError?.let(UiText::Literal) ?: providerState.setupError()

private fun notSetUpFailure(providerState: ProviderState): UiText? =
    if (providerState is Readiness.NotSetUp) UiText.Resource(R.string.default_model_error_load) else null

private fun applyQueryResult(
    current: DefaultModelInternals,
    requestGeneration: Long,
    result: Result<ProviderCatalog, UiText>,
): DefaultModelInternals {
    if (current.generation != requestGeneration) return current
    return when (result) {
        is Result.Success -> current.copy(
            scope = if (!result.value.hasScopes) null
            else if (current.scope != null) parseModelScope(result.value.scope)
            else null,
            queryCatalog = result.value,
            querying = false,
            queryError = null,
        )
        is Result.Failure -> current.copy(querying = false, queryError = result.error)
    }
}

private fun clearQuerying(current: DefaultModelInternals, requestGeneration: Long): DefaultModelInternals =
    if (current.generation == requestGeneration) stopQuerying(current) else current

private fun stopQuerying(current: DefaultModelInternals): DefaultModelInternals =
    if (current.querying) current.copy(querying = false) else current

class DefaultModelViewModel(
    private val session: ProviderModelsClient,
    private val analytics: AppAnalytics,
) : ViewModel() {
    private val internals = MutableStateFlow(DefaultModelInternals(providerState = session.state.value))
    val state: StateFlow<DefaultModelUiState> = internals
        .map(::projectDefaultModelState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, projectDefaultModelState(internals.value))

    init {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.state.collect { providerState ->
                val nextCanonical = providerState.canonicalCatalog()
                internals.update { current ->
                    if (current.providerState.canonicalCatalog() != nextCanonical) {
                        current.copy(
                            providerState = providerState,
                            scope = if (nextCanonical?.hasScopes == false) null else current.scope,
                            generation = current.generation + 1L,
                            querying = true,
                            queryError = null,
                            saveError = null,
                        )
                    } else {
                        current.copy(providerState = providerState)
                    }
                }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var activeJob: Job? = null
            internals
                .map { DefaultModelQueryKey(it.generation, it.search, it.scope) }
                .distinctUntilChangedBy { it.generation }
                .collect { key ->
                    activeJob?.cancel()
                    activeJob = launch {
                        var settled = false
                        try {
                            val query = ProviderQuery(modelSearch = key.search, scope = key.scope?.toWireValue())
                            val result = executeQuery(query)
                            currentCoroutineContext().ensureActive()
                            settled = true
                            internals.update { current -> applyQueryResult(current, key.generation, result) }
                        } finally {
                            if (!settled) internals.update { current -> clearQuerying(current, key.generation) }
                        }
                    }
                }
        }
        viewModelScope.launch {
            captureResult({ it.message ?: "Could not refresh models." }) {
                session.refresh()
            }.flatMap { it }.handleFailure { }
        }
    }

    fun setSearch(search: String) {
        internals.update { current ->
            if (current.search == search) {
                current.copy(saveError = null)
            } else {
                current.copy(
                    search = search,
                    scope = if (current.queryCatalog?.hasScopes == false) null else current.scope,
                    generation = current.generation + 1L,
                    querying = true,
                    queryError = null,
                    saveError = null,
                )
            }
        }
    }

    fun setScope(scope: DefaultModelScope) {
        internals.update { current ->
            when {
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
        }
    }

    suspend fun select(model: ModelRef): Result<Unit, UiText> {
        currentCoroutineContext().ensureActive()
        val startGeneration = internals.value.generation
        val completingSetup = session.state.value !is Readiness.Ready
        internals.update { current -> current.copy(saveError = null) }
        val result = captureResult({ it.message.orEmpty() }) { session.setDefault(model) }.flatMap { it }
        currentCoroutineContext().ensureActive()
        return applySelectResult(startGeneration, model, completingSetup, result)
    }

    private fun applySelectResult(
        startGeneration: Long,
        model: ModelRef,
        completingSetup: Boolean,
        result: Result<Unit, String>,
    ): Result<Unit, UiText> = when (result) {
        is Result.Success -> {
            analytics.log(ModelSelected(model.provider, model.modelId))
            if (completingSetup) analytics.log(SetupAppEvent.ModelSetupCompleted)
            internals.update { current -> current.copy(saveError = null) }
            Result.Success(Unit)
        }
        is Result.Failure -> {
            val error = selectErrorText(result.error)
            internals.update { current ->
                if (current.generation == startGeneration) current.copy(saveError = error) else current
            }
            Result.Failure(error)
        }
    }

    private fun selectErrorText(message: String): UiText =
        if (message.isBlank()) UiText.Resource(R.string.default_model_error_load) else UiText.Literal(message)

    private suspend fun executeQuery(query: ProviderQuery): Result<ProviderCatalog, UiText> =
        captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.default_model_error_load) }) {
            session.query(query).fold(
                onSuccess = { Result.Success(it) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }
}
