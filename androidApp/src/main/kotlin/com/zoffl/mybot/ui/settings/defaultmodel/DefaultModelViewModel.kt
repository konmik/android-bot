package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.utils.restartableLoadOperation
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.launch

data class DefaultModelUiState(
    val search: String = "", val scope: String? = null, val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val saving: Boolean = false, val error: String? = null,
)

private data class DefaultModelLocalState(
    val search: String = "", val scope: String? = null, val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val saving: Boolean = false, val error: String? = null,
)

private fun providerCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

private fun ProviderCatalog.withCanonical(canonical: ProviderCatalog?): ProviderCatalog = if (canonical == null) this else copy(
    providers = canonical.providers, displayModels = canonical.displayModels, defaultModel = canonical.defaultModel,
    modelEffort = canonical.modelEffort,
    refreshing = canonical.refreshing, refreshError = canonical.refreshError, selectionError = canonical.selectionError,
)

private fun defaultModelState(local: DefaultModelLocalState, provider: ProviderState) = DefaultModelUiState(
    local.search, local.scope, local.catalog?.withCanonical(providerCatalog(provider)), local.loading, local.saving, local.error)

class DefaultModelViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val local = MutableStateFlow(DefaultModelLocalState())
    val state: StateFlow<DefaultModelUiState> = combine(local, session.state, ::defaultModelState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, defaultModelState(local.value, session.state.value))
    private data class QueryRequest(val query: ProviderQuery, val canonical: ProviderCatalog?)
    private data class QueryResult(val request: QueryRequest, val result: Result<ProviderCatalog, String>)
    private var requested: QueryRequest? = null
    private val loadQuery = viewModelScope.restartableLoadOperation<QueryResult?, String>(
        load = {
            val request = requested
            if (request == null) Result.Success(null) else Result.Success(QueryResult(request, session.query(request.query)))
        },
        exceptionToFailure = { it.message ?: "Could not load model settings." },
        onResult = { result ->
            val loaded = when (result) {
                is Result.Success -> result.value
                is Result.Failure -> requested?.let { QueryResult(it, Result.Failure(result.error)) }
            }
            if (loaded != null) {
                if (loaded.request.canonical != canonical() || loaded.request.query != currentQuery()) {
                    if (!local.value.saving) reloadQuery()
                }
                else when (val queryResult = loaded.result) {
                    is Result.Success -> {
                        requested = loaded.request.copy(query = loaded.request.query.copy(scope = queryResult.value.scope))
                        local.value = local.value.copy(catalog = queryResult.value, scope = queryResult.value.scope, loading = false)
                    }
                    is Result.Failure -> local.value = local.value.copy(error = queryResult.error, loading = false)
                }
            }
        },
    )

    init {
        session.state.map(::providerCatalog).distinctUntilChanged().onEach {
            if (requested != null && requested?.canonical != canonical() && !local.value.saving) reloadQuery()
        }.launchIn(viewModelScope)
    }

    private fun canonical() = providerCatalog(session.state.value)?.copy(refreshing = false, refreshError = null, modelEffort = null)

    private fun currentQuery() = ProviderQuery(modelSearch = local.value.search, scope = local.value.scope)

    private fun reloadQuery() {
        requested = QueryRequest(currentQuery(), canonical())
        local.value = local.value.copy(loading = true)
        loadQuery()
    }

    fun resume() { query(local.value.scope) }

    fun editSearch(value: String) {
        if (value == local.value.search) return
        local.value = local.value.copy(search = value)
        query(local.value.scope)
    }

    fun query(scope: String?) {
        local.value = local.value.copy(scope = scope, error = null)
        if (!local.value.saving) reloadQuery()
    }

    fun select(model: ModelRef) = save { session.setDefault(model) }

    fun selectEffort(level: String) {
        val effort = providerCatalog(session.state.value)?.modelEffort ?: return
        save { session.setModelEffort(effort.model, level) }
    }

    private fun save(operation: suspend () -> Result<Unit, String>) {
        if (local.value.saving) return
        local.value = local.value.copy(saving = true, error = null)
        viewModelScope.launch {
            try {
                operation().handleFailure { local.value = local.value.copy(error = it); return@launch }
            } finally {
                local.value = local.value.copy(saving = false)
                if (requested != null && requested != QueryRequest(currentQuery(), canonical())) reloadQuery()
            }
        }
    }
}
