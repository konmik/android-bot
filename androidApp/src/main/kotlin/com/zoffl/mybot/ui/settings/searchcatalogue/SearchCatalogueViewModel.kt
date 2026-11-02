package com.zoffl.mybot.ui.settings.searchcatalogue

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.utils.restartableLoadOperation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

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

    private val loadSettings = viewModelScope.restartableLoadOperation(
        load = settings::loadCatalogue,
        exceptionToFailure = { "Could not load search engines." },
        onResult = { result ->
            local.update { current ->
                when (result) {
                    is Result.Success -> current.copy(busy = false)
                    is Result.Failure -> current.copy(message = "Could not load search engines.", busy = false)
                }
            }
        },
    )

    init { if (local.value.busy) reload() }

    fun editQuery(query: String) { local.update { it.copy(query = query) } }

    fun reload() {
        local.update { it.copy(busy = true, message = null) }
        loadSettings()
    }
}
