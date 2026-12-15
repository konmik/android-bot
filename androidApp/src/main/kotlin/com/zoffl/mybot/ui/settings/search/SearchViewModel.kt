package com.zoffl.mybot.ui.settings.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class SearchEngineRow(val id: String, val name: String, val description: String)

sealed interface SearchScreenState {
    data object Loading : SearchScreenState
    data class Unavailable(val message: String?) : SearchScreenState
    data class Loaded(val engines: List<SearchEngineRow>, val defaultEngine: String?) : SearchScreenState
}

private fun searchScreenState(source: SearchState): SearchScreenState = when (source) {
    Readiness.Loading -> SearchScreenState.Loading
    Readiness.NotSetUp -> SearchScreenState.Unavailable(null)
    is Readiness.Ready -> searchRows(source.state.settings, source.state.defaultEngine)
    is Readiness.Partial -> source.state.settings?.let { searchRows(it, null) } ?: SearchScreenState.Unavailable(source.state.error)
}

private fun searchRows(settings: SearchSettings, defaultEngine: String?) = SearchScreenState.Loaded(settings.providers.map { engine ->
    val description = when {
        defaultEngine == engine.id -> "Default search engine"
        engine.id in settings.configuredKeys -> "API key saved"
        engine.requiresKey -> "API key required"
        engine.hasApiKey -> "API key optional"
        else -> "No API key needed"
    }
    SearchEngineRow(engine.id, engine.displayName, description)
}, defaultEngine)

class SearchViewModel(private val settings: StoredWebSearch) : ViewModel() {
    private val stateful: Stateful<SearchScreenState> = stateful(
        scope = viewModelScope,
        initial = searchScreenState(settings.state.value),
        reduce = { searchScreenState(it) },
        combined = settings.state,
    )
    val state: StateFlow<SearchScreenState> = stateful.state

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }
}
