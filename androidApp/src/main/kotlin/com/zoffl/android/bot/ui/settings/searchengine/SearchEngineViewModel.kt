package com.zoffl.android.bot.ui.settings.searchengine

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.SetupAppEvent
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.LoadedSearchEngine
import com.zoffl.android.bot.stateful.search.SearchSettings
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.search.replacementSearchEngine
import com.zoffl.android.bot.stateful.search.searchEngineIds
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface DefaultEngineState {
    data object CurrentDefault : DefaultEngineState
    data object FirstEngine : DefaultEngineState
    data object Selectable : DefaultEngineState
    data object Unavailable : DefaultEngineState
}

sealed interface SearchEngineUiState {
    data object Loading : SearchEngineUiState

    data class Loaded(
        val engine: SearchEngine,
        val savedKey: String,
        val defaultState: DefaultEngineState,
        val deleteDescription: UiText? = null,
    ) : SearchEngineUiState

    data class Failed(val error: UiText) : SearchEngineUiState
}

private fun deleteDescriptionWithKey(
    engineId: String,
    defaultEngine: String?,
    replacement: SearchEngine?,
): UiText = when {
    defaultEngine != engineId -> UiText.Resource(R.string.search_engine_delete_detail)
    replacement == null -> UiText.Resource(R.string.search_engine_delete_detail_last)
    else -> UiText.Resource(R.string.search_engine_delete_detail_replacement, listOf(replacement.displayName))
}

private fun deleteDescriptionWithoutKey(
    engineId: String,
    defaultEngine: String?,
    replacement: SearchEngine?,
): UiText = when {
    defaultEngine != engineId -> UiText.Resource(R.string.search_engine_delete_detail_no_key)
    replacement == null -> UiText.Resource(R.string.search_engine_delete_detail_last_no_key)
    else -> UiText.Resource(R.string.search_engine_delete_detail_replacement_no_key, listOf(replacement.displayName))
}

private fun deleteDescriptionText(
    engineId: String,
    defaultEngine: String?,
    replacement: SearchEngine?,
    hasSavedKey: Boolean,
): UiText = if (hasSavedKey) {
    deleteDescriptionWithKey(engineId, defaultEngine, replacement)
} else {
    deleteDescriptionWithoutKey(engineId, defaultEngine, replacement)
}

private fun resolveDefaultState(engineId: String, source: SearchState): DefaultEngineState = when (source) {
    Readiness.Loading -> DefaultEngineState.Unavailable
    Readiness.NotSetUp -> DefaultEngineState.FirstEngine
    is Readiness.Ready -> resolveReadyDefaultState(engineId, source.state.defaultEngine, source.state.settings)
    is Readiness.Partial -> resolvePartialDefaultState(source.state)
}

private fun resolveReadyDefaultState(
    engineId: String,
    defaultEngine: String,
    settings: SearchSettings,
): DefaultEngineState = when {
    defaultEngine == engineId -> DefaultEngineState.CurrentDefault
    searchEngineIds(settings).isEmpty() -> DefaultEngineState.FirstEngine
    else -> DefaultEngineState.Selectable
}

private fun resolvePartialDefaultState(partial: SearchSetupState): DefaultEngineState = when (partial) {
    is SearchSetupState.NeedsDefault ->
        if (searchEngineIds(partial.settings).isEmpty()) DefaultEngineState.FirstEngine else DefaultEngineState.Selectable
    is SearchSetupState.Failed -> DefaultEngineState.Unavailable
}

private fun resolveDeleteDescription(
    engineId: String,
    adding: Boolean,
    source: SearchState,
): UiText? {
    if (adding) return null
    val [preferences, defaultEngine] = deleteSettingsSource(source) ?: return null
    val replacement = replacementSearchEngine(preferences, engineId)
    return deleteDescriptionText(engineId, defaultEngine, replacement, engineId in preferences.configuredKeys)
}

private fun deleteSettingsSource(source: SearchState): Pair<SearchSettings, String?>? = when (source) {
    is Readiness.Ready -> source.state.settings to source.state.defaultEngine
    is Readiness.Partial -> partialDeleteSettingsSource(source.state)
    Readiness.Loading, Readiness.NotSetUp -> null
}

private fun partialDeleteSettingsSource(partial: SearchSetupState): Pair<SearchSettings, String?>? =
    if (partial is SearchSetupState.NeedsDefault) partial.settings to null else null

private fun loadExceptionMessage(error: Exception): UiText {
    val message = if (error is IllegalArgumentException) error.message else null
    return if (message != null) UiText.Literal(message) else UiText.Resource(R.string.search_engine_error_load)
}

class SearchEngineViewModel(
    private val settings: StoredWebSearch,
    savedState: SavedStateHandle,
    private val analytics: AppAnalytics,
) : ViewModel() {
    private val engineId = savedState.get<String>("engine-id")!!
    private val adding = savedState.get<Boolean>("adding")!!
    private val mutableState = MutableStateFlow<SearchEngineUiState>(SearchEngineUiState.Loading)
    val state: StateFlow<SearchEngineUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            settings.state.collect { source ->
                mutableState.update { current ->
                    if (current is SearchEngineUiState.Loaded) {
                        current.copy(
                            defaultState = resolveDefaultState(current.engine.id, source),
                            deleteDescription = resolveDeleteDescription(current.engine.id, adding, source),
                        )
                    } else {
                        current
                    }
                }
            }
        }
        viewModelScope.launch { loadInitialEngine() }
    }

    private suspend fun loadInitialEngine() {
        val result = loadEngineSafely()
        currentCoroutineContext().ensureActive()
        val source = settings.state.value
        mutableState.update {
            when (result) {
                is Result.Success -> SearchEngineUiState.Loaded(
                    engine = result.value.engine,
                    savedKey = if (adding) "" else result.value.apiKey,
                    defaultState = resolveDefaultState(result.value.engine.id, source),
                    deleteDescription = resolveDeleteDescription(result.value.engine.id, adding, source),
                )
                is Result.Failure -> SearchEngineUiState.Failed(result.error)
            }
        }
    }

    private suspend fun loadEngineSafely(): Result<LoadedSearchEngine, UiText> = try {
        settings.loadEngine(engineId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(loadExceptionMessage(error))
    }

    suspend fun save(apiKey: String, useAsDefault: Boolean): Result<Unit, UiText> {
        val result = settings.saveEngine(engineId, apiKey, useAsDefault)
        if (result is Result.Success) {
            analytics.log(SetupAppEvent.WebSearchSetupCompleted(engineId)).handleFailure { log { it } }
            clearSavedKey()
        }
        return result
    }

    suspend fun delete(): Result<Unit, UiText> {
        if (adding) return Result.Failure(UiText.Resource(R.string.search_engine_error_unavailable))
        val result = settings.deleteEngine(engineId)
        if (result is Result.Success) clearSavedKey()
        return result
    }

    override fun onCleared() {
        clearSavedKey()
    }

    private fun clearSavedKey() {
        mutableState.update { current ->
            if (current is SearchEngineUiState.Loaded) current.copy(savedKey = "") else current
        }
    }
}
