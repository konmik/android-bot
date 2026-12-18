package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

sealed interface DefaultModelUiState {
    data object Loading : DefaultModelUiState

    data class Loaded(
        val catalog: ProviderCatalog,
        val error: String? = null,
        val search: String = "",
        val scope: String? = null,
        val querying: Boolean = false,
    ) : DefaultModelUiState

    data class Failed(val error: String) : DefaultModelUiState
}

private data class ModelQueryRequest(
    val search: String = "",
    val scope: String? = null,
    val generation: Long = 0L,
    val autoRun: Boolean = false,
    val querying: Boolean = false,
)

private object UnsetCanonical

private class ModelQueryCoordinator {
    private val mutableState = MutableStateFlow(ModelQueryRequest())
    val state: StateFlow<ModelQueryRequest> = mutableState.asStateFlow()

    fun requestFromUi(search: String, scope: String?) {
        mutableState.update { current ->
            if (current.search == search && current.scope == scope) current
            else ModelQueryRequest(
                search = search,
                scope = scope,
                generation = current.generation + 1L,
                autoRun = true,
                querying = true,
            )
        }
    }

    fun beginDirect(search: String, scope: String?): ModelQueryRequest = mutableState.updateAndGet { current ->
        ModelQueryRequest(
            search = search,
            scope = scope,
            generation = current.generation + 1L,
            autoRun = false,
            querying = true,
        )
    }

    fun beginReload(): ModelQueryRequest = mutableState.updateAndGet { current ->
        current.copy(generation = current.generation + 1L, autoRun = false, querying = true)
    }

    fun claimAutoRun(generation: Long): ModelQueryRequest? {
        val previous = mutableState.getAndUpdate { current ->
            if (current.generation == generation && current.autoRun) current.copy(autoRun = false)
            else current
        }
        return if (previous.generation == generation && previous.autoRun) previous.copy(autoRun = false) else null
    }

    fun finish(generation: Long): Boolean {
        val previous = mutableState.getAndUpdate { current ->
            if (current.generation == generation) current.copy(querying = false) else current
        }
        return previous.generation == generation
    }
}

private fun providerCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

private fun canonicalCatalog(source: ProviderState): ProviderCatalog? =
    providerCatalog(source)?.copy(refreshing = false, refreshError = null, modelEffort = null, connectedDraftId = null)

private fun ProviderCatalog.withCanonical(canonical: ProviderCatalog?): ProviderCatalog = if (canonical == null) this else copy(
    providers = canonical.providers,
    displayModels = canonical.displayModels,
    defaultModel = canonical.defaultModel,
    refreshing = canonical.refreshing,
    refreshError = canonical.refreshError,
    selectionError = canonical.selectionError,
)

private fun reduceDefaultModel(current: DefaultModelUiState, provider: ProviderState): DefaultModelUiState {
    val raw = providerCatalog(provider) ?: return current
    return when (current) {
        is DefaultModelUiState.Loaded -> current.copy(catalog = current.catalog.withCanonical(raw))
        DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> current
    }
}

class DefaultModelViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val coordinator = ModelQueryCoordinator()
    private val stateful: Stateful<DefaultModelUiState> = stateful(
        scope = viewModelScope,
        initial = reduceDefaultModel(DefaultModelUiState.Loading, session.state.value),
        reduce = { provider -> reduceDefaultModel(this, provider) },
        combined = session.state,
    )
    val state: StateFlow<DefaultModelUiState> = stateful.state

    init {
        viewModelScope.launch {
            session.refresh().handleFailure { error ->
                stateful.update {
                    when (this) {
                        is DefaultModelUiState.Loaded -> copy(error = error)
                        DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> DefaultModelUiState.Failed(error)
                    }
                }
            }
        }
        viewModelScope.launch {
            val queryScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
            var lastCanonical: Any? = UnsetCanonical
            combine(
                session.state.map(::canonicalCatalog).distinctUntilChanged(),
                coordinator.state,
            ) { canonical, filter -> canonical to filter }.collect { (canonical, filter) ->
                if (canonical != lastCanonical) {
                    lastCanonical = canonical
                    queryScope.coroutineContext.cancelChildren()
                    val reload = coordinator.beginReload()
                    queryScope.launch { executeQuery(reload) }
                } else if (filter.autoRun) {
                    val claimed = coordinator.claimAutoRun(filter.generation) ?: return@collect
                    queryScope.coroutineContext.cancelChildren()
                    queryScope.launch { executeQuery(claimed) }
                }
            }
        }
    }

    fun setQuery(search: String, scope: String?) {
        coordinator.requestFromUi(search, scope)
    }

    suspend fun query(search: String = "", scope: String? = null) {
        val request = coordinator.beginDirect(search, scope)
        executeQuery(request)
    }

    private suspend fun executeQuery(request: ModelQueryRequest) {
        stateful.update {
            when (this) {
                is DefaultModelUiState.Loaded -> copy(search = request.search, scope = request.scope, querying = true)
                DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> this
            }
        }
        var published = false
        try {
            val result = captureResult({ it.message ?: "Could not load model settings." }) {
                session.query(ProviderQuery(modelSearch = request.search, scope = request.scope))
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            if (!coordinator.finish(request.generation)) return
            published = true
            stateful.update {
                when (result) {
                    is Result.Success -> {
                        val merged = if (this is DefaultModelUiState.Loaded) {
                            result.value.withCanonical(catalog)
                        } else {
                            result.value
                        }
                        DefaultModelUiState.Loaded(
                            catalog = merged,
                            search = request.search,
                            scope = request.scope,
                            querying = false,
                        )
                    }
                    is Result.Failure -> when (this) {
                        is DefaultModelUiState.Loaded -> copy(error = result.error, querying = false)
                        DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> DefaultModelUiState.Failed(result.error)
                    }
                }
            }
        } finally {
            if (!published && coordinator.finish(request.generation)) {
                stateful.update {
                    when (this) {
                        is DefaultModelUiState.Loaded -> copy(querying = false)
                        DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> this
                    }
                }
            }
        }
    }

    suspend fun select(model: ModelRef): Result<Unit, String> = session.setDefault(model)
}
