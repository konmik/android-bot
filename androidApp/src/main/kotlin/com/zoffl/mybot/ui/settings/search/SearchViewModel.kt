package com.zoffl.mybot.ui.settings.search

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class SearchEngineRow(val id: String, val name: String, @StringRes val descriptionRes: Int)

sealed interface SearchScreenState {
    data object Loading : SearchScreenState
    data class Unavailable(val message: String?) : SearchScreenState
    data class Loaded(val engines: List<SearchEngineRow>, val defaultEngine: String?) : SearchScreenState
}

private fun partialSearchScreenState(settings: SearchSettings?, error: String?): SearchScreenState =
    if (settings != null) searchRows(settings, null) else SearchScreenState.Unavailable(error)

private fun searchScreenState(source: SearchState): SearchScreenState = when (source) {
    Readiness.Loading -> SearchScreenState.Loading
    Readiness.NotSetUp -> SearchScreenState.Unavailable(null)
    is Readiness.Ready -> searchRows(source.state.settings, source.state.defaultEngine)
    is Readiness.Partial -> partialSearchScreenState(source.state.settings, source.state.error)
}

@StringRes
private fun searchEngineDescriptionRes(
    engine: SearchEngine,
    configuredKeys: Set<String>,
    defaultEngine: String?,
): Int = when {
    defaultEngine == engine.id -> R.string.search_engine_description_default
    engine.id in configuredKeys -> R.string.search_engine_description_key_saved
    engine.requiresKey -> R.string.search_engine_description_key_required
    engine.hasApiKey -> R.string.search_engine_description_key_optional
    else -> R.string.search_engine_description_no_key
}

private fun searchRows(settings: SearchSettings, defaultEngine: String?): SearchScreenState.Loaded =
    SearchScreenState.Loaded(
        settings.providers.map { engine ->
            SearchEngineRow(engine.id, engine.displayName, searchEngineDescriptionRes(engine, settings.configuredKeys, defaultEngine))
        },
        defaultEngine,
    )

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
