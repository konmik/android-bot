package com.zoffl.mybot.ui.settings.searchcatalogue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.engines
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SearchCatalogueUiState(
    val busy: Boolean = true,
    val message: String? = null,
    val engines: List<SearchEngine> = emptyList(),
)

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

private fun searchCatalogueState(search: SearchState, load: CatalogueLoad): SearchCatalogueUiState {
    val saved = when (search) {
        is Readiness.Ready -> search.state.settings.engines
        is Readiness.Partial -> search.state.settings?.engines
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val engines = if (saved == null) emptyList() else load.providers.filter { it.id !in saved }
    val busy = load is CatalogueLoad.ReadingCatalogue || load is CatalogueLoad.ReadingSettings
    val message = if (load is CatalogueLoad.SettingsUnavailable) "Could not load search engines." else null
    return SearchCatalogueUiState(busy, message, engines)
}

class SearchCatalogueViewModel(
    private val settings: StoredWebSearch,
    private val catalogue: SearchEngineCatalogue,
) : ViewModel() {
    private val load = MutableStateFlow<CatalogueLoad>(CatalogueLoad.ReadingCatalogue)
    val state: StateFlow<SearchCatalogueUiState> = combine(settings.state, load, ::searchCatalogueState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, searchCatalogueState(settings.state.value, load.value))

    init {
        viewModelScope.launch {
            val providers = catalogue.load()
            load.value = CatalogueLoad.ReadingSettings(providers)
            val result = captureResult("Could not load search engines.") { settings.load() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            load.value = if (result is Result.Failure) CatalogueLoad.SettingsUnavailable(providers) else CatalogueLoad.Loaded(providers)
        }
    }
}
