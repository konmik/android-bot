package com.zoffl.mybot.ui.settings.searchcatalogue

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SearchCatalogueUiState(val search: SearchState = Readiness.Loading, val query: String = "",
    val busy: Boolean = true, val message: String? = null, val providers: List<SearchEngine> = emptyList())

private data class SearchCatalogueLocalState(val query: String = "", val busy: Boolean = true, val message: String? = null,
    val providers: List<SearchEngine> = emptyList())

private fun searchCatalogueState(search: SearchState, local: SearchCatalogueLocalState) =
    SearchCatalogueUiState(search, local.query, local.busy, local.message, local.providers)

private fun needsSettings(source: SearchState): Boolean = when (source) {
    is Readiness.Ready -> false
    is Readiness.Partial -> source.state.settings == null
    Readiness.Loading, Readiness.NotSetUp -> true
}

class SearchCatalogueViewModel(
    private val settings: StoredWebSearch,
    private val catalogue: SearchEngineCatalogue,
    private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val local = MutableStateFlow(SearchCatalogueLocalState())
    val state: StateFlow<SearchCatalogueUiState> = combine(settings.state, local, ::searchCatalogueState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, searchCatalogueState(settings.state.value, local.value))

    init {
        viewModelScope.launch {
            val providers = withContext(ioDispatcher) { catalogue.load() }
            local.update { it.copy(providers = providers) }
            val error = "Could not load search engines."
            val result = if (needsSettings(settings.state.value)) captureResult(error) { settings.load() }.flatMap { it }
                else Result.Success(Unit)
            currentCoroutineContext().ensureActive()
            local.update { it.copy(busy = false, message = if (result is Result.Failure) error else null) }
        }
    }

    fun editQuery(query: String) { local.update { it.copy(query = query) } }
}
