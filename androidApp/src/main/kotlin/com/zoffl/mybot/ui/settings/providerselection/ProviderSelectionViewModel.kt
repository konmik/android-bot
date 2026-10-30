package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.settings.ProviderSession
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class ProviderSelectionUiState(
    val method: String, val search: String = "", val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val error: String? = null,
)

class ProviderSelectionViewModel(private val session: ProviderSession, private val method: String) : ViewModel() {
    private val mutableState = MutableStateFlow(ProviderSelectionUiState(method))
    val state = mutableState.asStateFlow()
    private class QueryRequest(val query: ProviderQuery)
    private val requested = MutableStateFlow<QueryRequest?>(null)

    init {
        viewModelScope.launch {
            combine(requested, session.state.map { it.catalog?.copy(refreshing = false, refreshError = null) }.distinctUntilChanged()) { query, canonical -> query to canonical }
                .collectLatest { (request, canonical) ->
                    if (request == null) return@collectLatest
                    val query = request.query
                    mutableState.value = state.value.copy(loading = true, error = null)
                    try {
                        val result = session.query(query)
                        currentCoroutineContext().ensureActive()
                        if (requested.value !== request || session.state.value.catalog?.copy(refreshing = false, refreshError = null) != canonical) return@collectLatest
                        when (result) {
                            is Result.Success -> mutableState.value = state.value.copy(catalog = result.value)
                            is Result.Failure -> mutableState.value = state.value.copy(error = result.error)
                        }
                    } finally { mutableState.value = state.value.copy(loading = false) }
                }
        }
    }

    fun resume() { requested.value = QueryRequest(query()) }
    fun pause() { requested.value = null; mutableState.value = state.value.copy(loading = false) }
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
