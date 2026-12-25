package com.zoffl.android.bot.ui.settings.search

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.SearchSettings
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class SearchEngineRow(val id: String, val name: String, @StringRes val descriptionRes: Int)

sealed interface SearchScreenState {
    data object Loading : SearchScreenState
    data class Unavailable(val message: String) : SearchScreenState
    data class Loaded(
        val engines: List<SearchEngineRow>,
        @StringRes val footerNoteRes: Int? = null,
    ) : SearchScreenState
}

private fun partialSearchScreenState(partial: SearchSetupState): SearchScreenState = when (partial) {
    is SearchSetupState.NeedsDefault -> searchRows(partial.settings, defaultEngine = null)
    is SearchSetupState.Failed -> SearchScreenState.Unavailable(partial.error)
}

private fun searchScreenState(source: SearchState): SearchScreenState = when (source) {
    Readiness.Loading -> SearchScreenState.Loading
    Readiness.NotSetUp -> searchRows(SearchSettings(), defaultEngine = null)
    is Readiness.Ready -> searchRows(source.state.settings, source.state.defaultEngine)
    is Readiness.Partial -> partialSearchScreenState(source.state)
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

@StringRes
private fun footerNoteResOf(settings: SearchSettings, defaultEngine: String?): Int? = when {
    settings.providers.isEmpty() -> null
    defaultEngine == null -> R.string.search_note_select_default
    else -> R.string.search_note_default_only
}

private fun searchRows(settings: SearchSettings, defaultEngine: String?): SearchScreenState.Loaded =
    SearchScreenState.Loaded(
        engines = settings.providers.map { engine ->
            SearchEngineRow(engine.id, engine.displayName, searchEngineDescriptionRes(engine, settings.configuredKeys, defaultEngine))
        },
        footerNoteRes = footerNoteResOf(settings, defaultEngine),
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
