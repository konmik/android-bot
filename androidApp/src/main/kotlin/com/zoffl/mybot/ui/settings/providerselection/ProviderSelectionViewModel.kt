package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.utils.restartableLoadOperation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn

data class ProviderSelectionUiState(
    val method: String, val search: String = "", val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val error: String? = null,
)

class ProviderSelectionViewModel(private val session: ProviderModelsClient, savedState: SavedStateHandle) : ViewModel() {
    private val method = savedState.get<String>("method")!!
    private val mutableState = MutableStateFlow(ProviderSelectionUiState(method))
    val state = mutableState.asStateFlow()
    private data class QueryRequest(val query: ProviderQuery, val canonical: ProviderCatalog?)
    private data class QueryResult(val request: QueryRequest, val result: Result<ProviderCatalog, String>)
    private var requested: QueryRequest? = null
    private val loadQuery = viewModelScope.restartableLoadOperation<QueryResult?, String>(
        load = {
            val request = requested
            if (request == null) Result.Success(null) else Result.Success(QueryResult(request, session.query(request.query)))
        },
        exceptionToFailure = { it.message ?: "Could not load provider settings." },
        onResult = { result ->
            val loaded = when (result) {
                is Result.Success -> result.value
                is Result.Failure -> requested?.let { QueryResult(it, Result.Failure(result.error)) }
            }
            if (loaded != null) {
                if (loaded.request.canonical != canonical()) resume()
                else when (val queryResult = loaded.result) {
                    is Result.Success -> mutableState.value = state.value.copy(catalog = queryResult.value, loading = false)
                    is Result.Failure -> mutableState.value = state.value.copy(error = queryResult.error, loading = false)
                }
            }
        },
    )

    init {
        session.state.map { source ->
            when (source) {
                is Readiness.Ready -> source.state.catalog.copy(refreshing = false, refreshError = null)
                is Readiness.Partial -> source.state.catalog?.copy(refreshing = false, refreshError = null)
                Readiness.Loading, Readiness.NotSetUp -> null
            }
        }.distinctUntilChanged().onEach { canonical ->
            if (requested != null && requested?.canonical != canonical) resume()
        }.launchIn(viewModelScope)
    }

    private fun canonical() = (when (val source = session.state.value) {
        is Readiness.Ready -> source.state.catalog
        is Readiness.Partial -> source.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }).let { it?.copy(refreshing = false, refreshError = null) }

    fun resume() {
        requested = QueryRequest(query(), canonical())
        mutableState.value = state.value.copy(loading = true, error = null)
        loadQuery()
    }

    fun editSearch(value: String) {
        if (value == state.value.search) return
        mutableState.value = state.value.copy(search = value)
        resume()
    }

    fun query() = ProviderQuery(providerSearch = state.value.search, method = method)
    fun providers(catalog: ProviderCatalog) = catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { provider -> provider.methods.any { it.id == method } }
}
