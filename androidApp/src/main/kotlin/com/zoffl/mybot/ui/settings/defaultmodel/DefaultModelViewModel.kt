package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.settings.ProviderSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
    private class QueryRequest(val query: ProviderQuery)
    private val requested = MutableStateFlow<QueryRequest?>(null)
    private var resumed = false

    init {
        viewModelScope.launch {
            session.state.map { it.catalog }.distinctUntilChanged().collect { catalog ->
                if (catalog != null) mutableState.value = state.value.copy(catalog = state.value.catalog?.withCanonical(catalog))
            }
        }
        viewModelScope.launch {
            combine(requested, session.state.map { it.catalog?.copy(refreshing = false, refreshError = null) }.distinctUntilChanged()) { query, canonical -> query to canonical }
                .collectLatest { (request, canonical) ->
                    if (request == null) return@collectLatest
                    val query = request.query
                    mutableState.value = state.value.copy(loading = true)
                    try {
                        val result = session.query(query)
                        currentCoroutineContext().ensureActive()
                        if (requested.value !== request || session.state.value.catalog?.copy(refreshing = false, refreshError = null) != canonical) return@collectLatest
                        when (result) {
                            is Result.Success -> mutableState.value = state.value.copy(catalog = result.value.withCanonical(session.state.value.catalog), scope = result.value.scope)
                            is Result.Failure -> mutableState.value = state.value.copy(error = result.error)
                        }
                    } finally { mutableState.value = state.value.copy(loading = false) }
                }
        }
    }

    private fun ProviderCatalog.withCanonical(canonical: ProviderCatalog?): ProviderCatalog = if (canonical == null) this else copy(
        providers = canonical.providers, displayModels = canonical.displayModels, defaultModel = canonical.defaultModel,
        refreshing = canonical.refreshing, refreshError = canonical.refreshError, selectionError = canonical.selectionError,
    )

    fun resume() { resumed = true; query(state.value.scope) }

    fun pause() {
        resumed = false
        requested.value = null
        mutableState.value = state.value.copy(loading = false)
    }

    fun editSearch(value: String) {
        if (value == state.value.search) return
        mutableState.value = state.value.copy(search = value)
        query(state.value.scope)
    }

    fun query(scope: String?) {
        mutableState.value = state.value.copy(scope = scope, error = null)
        if (!state.value.saving) requested.value = QueryRequest(ProviderQuery(modelSearch = state.value.search, scope = scope))
    }

    fun select(model: ModelRef) {
        if (state.value.saving) return
        requested.value = null
        mutableState.value = state.value.copy(saving = true, loading = false, error = null)
        viewModelScope.launch {
            try {
                session.setDefault(model).handleFailure { mutableState.value = state.value.copy(error = it); return@launch }
            } catch (cancelled: CancellationException) { throw cancelled }
            finally {
                mutableState.value = state.value.copy(saving = false)
                if (resumed) requested.value = QueryRequest(ProviderQuery(modelSearch = state.value.search, scope = state.value.scope))
            }
        }
    }
}
