package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.canonicalCatalog
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.stateful.settings.setupError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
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

enum class DefaultModelActivity {
    Idle,
    Reloading,
    Saving,
}

data class DefaultModelScopeSelector(
    val selected: DefaultModelScope,
)

sealed interface DefaultModelUiState {
    data object Loading : DefaultModelUiState

    data class Loaded(
        val search: String = "",
        val scopeSelector: DefaultModelScopeSelector? = null,
        val models: List<DefaultModelChoice> = emptyList(),
        val diagnostics: List<String> = emptyList(),
        val refreshError: UiText? = null,
        val error: UiText? = null,
        val activity: DefaultModelActivity = DefaultModelActivity.Idle,
    ) : DefaultModelUiState

    data class Failed(val error: UiText) : DefaultModelUiState
}

private data class DefaultModelInternals(
    val search: String = "",
    val scope: DefaultModelScope? = null,
    val generation: Long = 0L,
    val queryCatalog: ProviderCatalog? = null,
    val querying: Boolean = false,
    val queryError: UiText? = null,
    val saving: Boolean = false,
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
    val defaultModel = if (canonical != null) canonical.defaultModel else queryCatalog.defaultModel
    val refreshError = if (canonical != null) canonical.refreshError else queryCatalog.refreshError
    val selectionError = if (canonical != null) canonical.selectionError else queryCatalog.selectionError
    val choices = queryCatalog.models.map { choice ->
        val ref = modelRefOf(choice)
        DefaultModelChoice(ref = ref, name = choice.name, selected = ref == defaultModel)
    }
    val selectedScope = effectiveModelScope(internals) ?: parseModelScope(queryCatalog.scope)
    val activity = when {
        internals.saving -> DefaultModelActivity.Saving
        internals.querying || canonical?.refreshing == true -> DefaultModelActivity.Reloading
        else -> DefaultModelActivity.Idle
    }
    return DefaultModelUiState.Loaded(
        search = internals.search,
        scopeSelector = if (queryCatalog.hasScopes) DefaultModelScopeSelector(selectedScope) else null,
        models = choices,
        diagnostics = queryCatalog.diagnostics,
        refreshError = refreshError?.let(UiText::Literal),
        error = internals.saveError ?: internals.queryError ?: selectionError?.let(UiText::Literal),
        activity = activity,
    )
}

private fun projectDefaultModelState(
    providerState: ProviderState,
    internals: DefaultModelInternals,
): DefaultModelUiState {
    val canonical = providerState.catalog()
    val queryCatalog = internals.queryCatalog
    if (queryCatalog != null) {
        return projectLoadedState(canonical, queryCatalog, internals)
    }
    if (internals.querying && internals.queryError == null) return DefaultModelUiState.Loading
    val failure = internals.queryError ?: canonical?.refreshError?.let(UiText::Literal) ?: providerState.setupError()
    if (failure != null) return DefaultModelUiState.Failed(failure)
    if (providerState is Readiness.NotSetUp) {
        return DefaultModelUiState.Failed(UiText.Resource(R.string.default_model_error_load))
    }
    return DefaultModelUiState.Loading
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedDefaultModelStateFlow(
    private val providerState: StateFlow<ProviderState>,
    private val internals: StateFlow<DefaultModelInternals>,
) : StateFlow<DefaultModelUiState> {
    override val value: DefaultModelUiState
        get() = projectDefaultModelState(providerState.value, internals.value)

    override val replayCache: List<DefaultModelUiState>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<DefaultModelUiState>): Nothing {
        combine(providerState, internals, ::projectDefaultModelState)
            .distinctUntilChanged()
            .collect(collector)
        awaitCancellation()
    }
}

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

private fun applySelectResult(
    current: DefaultModelInternals,
    result: Result<Unit, String>,
): DefaultModelInternals = when (result) {
    is Result.Success -> current.copy(saving = false, saveError = null)
    is Result.Failure -> current.copy(
        saving = false,
        saveError = result.error.takeIf(String::isNotBlank)?.let(UiText::Literal)
            ?: UiText.Resource(R.string.default_model_error_load),
    )
}

class DefaultModelViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val jobLock = Any()
    private var activeJob: Job? = null
    private val internals = MutableStateFlow(DefaultModelInternals())
    val state: StateFlow<DefaultModelUiState> = DerivedDefaultModelStateFlow(session.state, internals)

    init {
        val initialCanonical = session.state.value.canonicalCatalog()
        startReload(initialCanonical?.hasScopes)
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var lastCanonical = initialCanonical
            session.state.collect { providerState ->
                val nextCanonical = providerState.canonicalCatalog()
                if (nextCanonical != lastCanonical) {
                    lastCanonical = nextCanonical
                    startReload(nextCanonical?.hasScopes)
                }
            }
        }
        viewModelScope.launch {
            captureResult({ it.message.orEmpty() }) { session.refresh() }
        }
    }

    fun setSearch(search: String) {
        val previous = internals.getAndUpdate { current ->
            when {
                current.saving -> current
                current.search == search -> current.copy(saveError = null)
                else -> current.copy(
                    search = search,
                    scope = if (current.queryCatalog?.hasScopes == false) null else current.scope,
                    generation = current.generation + 1L,
                    querying = true,
                    queryError = null,
                    saveError = null,
                )
            }
        }
        if (previous.saving || previous.search == search) return
        val effectiveScope = if (previous.queryCatalog?.hasScopes == false) null else previous.scope
        launchQuery(ProviderQuery(modelSearch = search, scope = effectiveScope?.toWireValue()), previous.generation + 1L)
    }

    fun setScope(scope: DefaultModelScope) {
        val previous = internals.getAndUpdate { current ->
            when {
                current.saving -> current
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
        if (previous.saving || previous.queryCatalog?.hasScopes == false || effectiveModelScope(previous) == scope) return
        launchQuery(ProviderQuery(modelSearch = previous.search, scope = scope.toWireValue()), previous.generation + 1L)
    }

    fun select(model: ModelRef) {
        val canonicalRefreshing = session.state.value.catalog()?.refreshing == true
        val previous = internals.getAndUpdate { current ->
            if (current.saving || current.querying || current.queryCatalog == null || canonicalRefreshing) current
            else current.copy(saving = true, saveError = null)
        }
        if (previous.saving || previous.querying || previous.queryCatalog == null || canonicalRefreshing) return
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                var completed = false
                try {
                    val result = captureResult({ it.message ?: "" }) { session.setDefault(model) }.flatMap { it }
                    currentCoroutineContext().ensureActive()
                    completed = true
                    internals.update { current -> applySelectResult(current, result) }
                } finally {
                    if (!completed) internals.update { it.copy(saving = false) }
                }
            }
        } finally {
            if (!launched) internals.update { it.copy(saving = false) }
        }
    }

    private fun startReload(hasScopes: Boolean?) {
        val next = internals.updateAndGet { current ->
            current.copy(
                scope = if (hasScopes == false) null else current.scope,
                generation = current.generation + 1L,
                querying = true,
                queryError = null,
                saveError = if (current.saving) current.saveError else null,
            )
        }
        launchQuery(ProviderQuery(modelSearch = next.search, scope = next.scope?.toWireValue()), next.generation)
    }

    private fun launchQuery(query: ProviderQuery, requestGeneration: Long) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var settled = false
            try {
                val result = executeQuery(query)
                currentCoroutineContext().ensureActive()
                settled = true
                internals.update { current -> applyQueryResult(current, requestGeneration, result) }
            } finally {
                if (!settled) clearQuerying(requestGeneration)
            }
        }
        val replaced = synchronized(jobLock) {
            if (internals.value.generation == requestGeneration) {
                val existing = activeJob
                activeJob = job
                existing
            } else {
                job
            }
        }
        replaced?.cancel()
        if (replaced !== job && !job.start()) clearQuerying(requestGeneration)
    }

    private fun clearQuerying(requestGeneration: Long) {
        internals.update { current ->
            if (current.generation == requestGeneration && current.querying) {
                current.copy(querying = false)
            } else {
                current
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
