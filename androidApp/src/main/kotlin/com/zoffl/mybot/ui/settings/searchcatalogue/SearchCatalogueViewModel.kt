package com.zoffl.mybot.ui.settings.searchcatalogue

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchCatalogueUiState(val search: SearchState = Readiness.Loading, val query: String = "",
    val busy: Boolean = true, val message: String? = null)

private data class SearchCatalogueLocalState(val query: String = "", val busy: Boolean = true, val message: String? = null)

private fun searchCatalogueState(search: SearchState, local: SearchCatalogueLocalState) =
    SearchCatalogueUiState(search, local.query, local.busy, local.message)

private fun needsCatalogue(source: SearchState): Boolean = when (source) {
    is Readiness.Ready -> !source.state.settings.catalogueLoaded
    is Readiness.Partial -> source.state.settings?.catalogueLoaded != true
    Readiness.Loading, Readiness.NotSetUp -> true
}

class SearchCatalogueViewModel(private val settings: StoredWebSearch) : ViewModel() {
    private val local = MutableStateFlow(SearchCatalogueLocalState(busy = needsCatalogue(settings.state.value)))
    val state: StateFlow<SearchCatalogueUiState> = combine(settings.state, local, ::searchCatalogueState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, searchCatalogueState(settings.state.value, local.value))

    init {
        if (local.value.busy) viewModelScope.launch {
            val error = "Could not load search engines."
            val result = captureResult(error) { settings.loadCatalogue() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            local.update { it.copy(busy = false, message = if (result is Result.Failure) error else null) }
        }
    }

    fun editQuery(query: String) { local.update { it.copy(query = query) } }
}
