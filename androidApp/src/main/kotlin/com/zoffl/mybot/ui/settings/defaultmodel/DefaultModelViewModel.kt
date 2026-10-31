package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.settings.ProviderSession
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.utils.restartableLoadOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class DefaultModelUiState(
    val search: String = "", val scope: String? = null, val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val saving: Boolean = false, val error: String? = null,
)

class DefaultModelViewModel(private val session: ProviderSession) : ViewModel() {
    private val mutableState = MutableStateFlow(DefaultModelUiState())
    val state = mutableState.asStateFlow()
    private data class QueryRequest(val query: ProviderQuery, val canonical: ProviderCatalog?)
    private data class QueryResult(val request: QueryRequest, val result: Result<ProviderCatalog, String>)
    private var requested: QueryRequest? = null
    private val loadQuery = viewModelScope.restartableLoadOperation<QueryResult?, String>(
        load = {
            if (state.value.saving) Result.Success(null)
            else {
                val request = requested
                if (request == null) Result.Success(null) else Result.Success(QueryResult(request, session.query(request.query)))
            }
        },
        exceptionToFailure = { it.message ?: "Could not load model settings." },
        onResult = { result ->
            val loaded = when (result) {
                is Result.Success -> result.value
                is Result.Failure -> requested?.let { QueryResult(it, Result.Failure(result.error)) }
            }
            if (loaded != null && !state.value.saving) {
                if (loaded.request.canonical != canonical()) reloadQuery()
                else when (val queryResult = loaded.result) {
                    is Result.Success -> mutableState.value = state.value.copy(
                        catalog = queryResult.value.withCanonical(canonical()), scope = queryResult.value.scope, loading = false)
                    is Result.Failure -> mutableState.value = state.value.copy(error = queryResult.error, loading = false)
                }
            }
        },
    )

    init {
        viewModelScope.launch {
            session.state.map { source ->
                when (source) {
                    is Readiness.Ready -> source.state.catalog
                    is Readiness.Partial -> source.state.catalog
                    Readiness.Loading, Readiness.NotSetUp -> null
                }
            }.distinctUntilChanged().collect { catalog ->
                if (catalog != null) mutableState.value = state.value.copy(catalog = state.value.catalog?.withCanonical(catalog))
                if (requested != null && requested?.canonical != canonical() && !state.value.saving) reloadQuery()
            }
        }
    }

    private fun canonical() = (when (val source = session.state.value) {
        is Readiness.Ready -> source.state.catalog
        is Readiness.Partial -> source.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }).let { it?.copy(refreshing = false, refreshError = null) }

    private fun reloadQuery() {
        requested = QueryRequest(ProviderQuery(modelSearch = state.value.search, scope = state.value.scope), canonical())
        mutableState.value = state.value.copy(loading = true)
        loadQuery()
    }

    private fun ProviderCatalog.withCanonical(canonical: ProviderCatalog?): ProviderCatalog = if (canonical == null) this else copy(
        providers = canonical.providers, displayModels = canonical.displayModels, defaultModel = canonical.defaultModel,
        refreshing = canonical.refreshing, refreshError = canonical.refreshError, selectionError = canonical.selectionError,
    )

    fun resume() { query(state.value.scope) }

    fun editSearch(value: String) {
        if (value == state.value.search) return
        mutableState.value = state.value.copy(search = value)
        query(state.value.scope)
    }

    fun query(scope: String?) {
        mutableState.value = state.value.copy(scope = scope, error = null)
        if (!state.value.saving) reloadQuery()
    }

    fun select(model: ModelRef) {
        if (state.value.saving) return
        mutableState.value = state.value.copy(saving = true, loading = false, error = null)
        loadQuery()
        viewModelScope.launch {
            try {
                session.setDefault(model).handleFailure { mutableState.value = state.value.copy(error = it); return@launch }
            } catch (cancelled: CancellationException) { throw cancelled }
            finally {
                mutableState.value = state.value.copy(saving = false)
                reloadQuery()
            }
        }
    }
}
