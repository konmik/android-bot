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
import com.zoffl.mybot.stateful.search.engines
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

data class SearchCatalogueUiState(val query: String = "", val busy: Boolean = true, val message: String? = null,
    val engines: List<SearchEngine> = emptyList())

private sealed interface CatalogueLoad {
    data object ReadingCatalogue : CatalogueLoad
    data class ReadingSettings(val providers: List<SearchEngine>) : CatalogueLoad
    data class Loaded(val providers: List<SearchEngine>) : CatalogueLoad
    data class SettingsUnavailable(val providers: List<SearchEngine>) : CatalogueLoad
}

private val CatalogueLoad.providers: List<SearchEngine>
    get() = when (this) {
        CatalogueLoad.ReadingCatalogue -> emptyList()
        is CatalogueLoad.ReadingSettings -> providers
        is CatalogueLoad.Loaded -> providers
        is CatalogueLoad.SettingsUnavailable -> providers
    }

private data class SearchCatalogueLocalState(val query: String = "", val load: CatalogueLoad = CatalogueLoad.ReadingCatalogue)

private fun searchCatalogueState(search: SearchState, local: SearchCatalogueLocalState): SearchCatalogueUiState {
    val saved = when (search) {
        is Readiness.Ready -> search.state.settings.engines
        is Readiness.Partial -> search.state.settings?.engines
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val engines = if (saved == null) emptyList() else local.load.providers.filter { engine ->
        engine.id !in saved && (engine.displayName.contains(local.query, ignoreCase = true) || engine.id.contains(local.query, ignoreCase = true))
    }
    val busy = local.load is CatalogueLoad.ReadingCatalogue || local.load is CatalogueLoad.ReadingSettings
    val message = if (local.load is CatalogueLoad.SettingsUnavailable) "Could not load search engines." else null
    return SearchCatalogueUiState(local.query, busy, message, engines)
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
            local.update { it.copy(load = CatalogueLoad.ReadingSettings(providers)) }
            val result = captureResult("Could not load search engines.") { settings.load() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            local.update { it.copy(load = if (result is Result.Failure) CatalogueLoad.SettingsUnavailable(providers) else CatalogueLoad.Loaded(providers)) }
        }
    }

    fun editQuery(query: String) { local.update { it.copy(query = query) } }
}
