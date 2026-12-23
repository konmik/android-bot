package com.zoffl.mybot.ui.settings.searchengine

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.searchEngineIds
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface SearchEngineUiState {
    data class Loading(val adding: Boolean) : SearchEngineUiState

    data class Loaded(
        val engine: SearchEngine,
        val engineIds: Set<String>,
        val defaultEngine: String?,
        val savedKey: String,
        val savedDefault: Boolean,
        val engineId: String,
        val adding: Boolean,
        val deleteDescription: UiText,
    ) : SearchEngineUiState

    data class Failed(val adding: Boolean, val error: UiText) : SearchEngineUiState
}

val SearchEngineUiState.adding: Boolean
    get() = when (this) {
        is SearchEngineUiState.Loading -> adding
        is SearchEngineUiState.Loaded -> adding
        is SearchEngineUiState.Failed -> adding
    }

private fun searchPreferencesOf(source: SearchState): SearchSettings? = when (source) {
    is Readiness.Ready -> source.state.settings
    is Readiness.Partial -> (source.state as? SearchSetupState.NeedsDefault)?.settings
    else -> null
}

private fun defaultEngineOf(source: SearchState): String? =
    if (source is Readiness.Ready) source.state.defaultEngine else null

private fun replacementEngineOf(preferences: SearchSettings?, engineId: String): SearchEngine? {
    if (preferences == null) return null
    for (provider in preferences.providers) {
        if (provider.id != engineId) return provider
    }
    return null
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

private fun engineIdsOf(preferences: SearchSettings?): Set<String> =
    if (preferences == null) emptySet() else searchEngineIds(preferences)

private fun deleteDetail(engineId: String, source: SearchState): Triple<Set<String>, String?, UiText> {
    val preferences = searchPreferencesOf(source)
    val defaultEngine = defaultEngineOf(source)
    val replacement = replacementEngineOf(preferences, engineId)
    val hasSavedKey = preferences != null && engineId in preferences.configuredKeys
    return Triple(engineIdsOf(preferences), defaultEngine, deleteDescriptionText(engineId, defaultEngine, replacement, hasSavedKey))
}

private fun loadSearchSettingsError(error: String?): UiText =
    error?.let(UiText::Literal) ?: UiText.Resource(R.string.search_engine_error_load)

private fun partialPreferencesResult(partial: SearchSetupState): Result<Pair<SearchSettings, String?>, UiText> = when (partial) {
    is SearchSetupState.NeedsDefault -> Result.Success(partial.settings to null)
    is SearchSetupState.Failed -> Result.Failure(UiText.Literal(partial.error))
}

private fun resolveLoadedPreferences(source: SearchState): Result<Pair<SearchSettings, String?>, UiText> = when (source) {
    is Readiness.Ready -> Result.Success(source.state.settings to source.state.defaultEngine)
    is Readiness.Partial -> partialPreferencesResult(source.state)
    Readiness.NotSetUp -> Result.Success(SearchSettings() to null)
    Readiness.Loading -> Result.Failure(UiText.Resource(R.string.search_engine_error_load))
}

class SearchEngineViewModel(private val settings: StoredWebSearch, savedState: SavedStateHandle) : ViewModel() {
    private val engineId = savedState.get<String>("engine-id")!!
    private val adding = savedState.get<Boolean>("adding")!!
    private val stateful: Stateful<SearchEngineUiState> = stateful(
        scope = viewModelScope,
        initial = SearchEngineUiState.Loading(adding),
        reduce = { source ->
            if (this is SearchEngineUiState.Loaded) {
                val (ids, defaultEngine, description) = deleteDetail(engineId, source)
                copy(engineIds = ids, defaultEngine = defaultEngine, deleteDescription = description)
            } else this
        },
        combined = settings.state,
    )
    val state: StateFlow<SearchEngineUiState> = stateful.state

    init {
        viewModelScope.launch {
            loadInitialEngine()
        }
    }

    private suspend fun loadInitialEngine() {
        val result = loadEngineSafely()
        currentCoroutineContext().ensureActive()
        stateful.update { loadedOrFailedState(result) }
    }

    private suspend fun loadEngineSafely(): Result<SearchEngineUiState.Loaded, UiText> = try {
        loadEngine()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(loadExceptionMessage(error))
    }

    private fun loadExceptionMessage(error: Exception): UiText =
        if (error is IllegalArgumentException) loadSearchSettingsError(error.message)
        else UiText.Resource(R.string.search_engine_error_load)

    private fun loadedOrFailedState(result: Result<SearchEngineUiState.Loaded, UiText>): SearchEngineUiState =
        if (result is Result.Success) result.value
        else SearchEngineUiState.Failed(adding, (result as Result.Failure).error)

    private suspend fun readSavedKey(engine: SearchEngine): Result<String, UiText> {
        if (adding || !engine.hasApiKey) return Result.Success("")
        return settings.readApiKey(engineId).fold(
            onSuccess = { Result.Success(it) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }

    private fun buildLoadedState(
        source: SearchState,
        preferences: SearchSettings,
        defaultEngine: String?,
        engine: SearchEngine,
        savedKey: String,
    ): SearchEngineUiState.Loaded {
        val ids = searchEngineIds(preferences)
        val savedDefault = defaultEngine == engineId || ids.isEmpty()
        val (_, _, description) = deleteDetail(engineId, source)
        return SearchEngineUiState.Loaded(engine, ids, defaultEngine, savedKey, savedDefault, engineId, adding, description)
    }

    private suspend fun loadSavedKeyAndBuild(
        source: SearchState,
        preferences: SearchSettings,
        defaultEngine: String?,
        engine: SearchEngine,
    ): Result<SearchEngineUiState.Loaded, UiText> = when (val keyResult = readSavedKey(engine)) {
        is Result.Success -> Result.Success(buildLoadedState(source, preferences, defaultEngine, engine, keyResult.value))
        is Result.Failure -> keyResult
    }

    private suspend fun loadEngineDetails(
        source: SearchState,
        preferences: SearchSettings,
        defaultEngine: String?,
    ): Result<SearchEngineUiState.Loaded, UiText> {
        val engine = settings.findEngine(engineId) ?: return Result.Failure(UiText.Resource(R.string.search_engine_error_unavailable))
        return loadSavedKeyAndBuild(source, preferences, defaultEngine, engine)
    }

    private suspend fun loadEngineWithSource(source: SearchState): Result<SearchEngineUiState.Loaded, UiText> =
        when (val prefs = resolveLoadedPreferences(source)) {
            is Result.Success -> loadEngineDetails(source, prefs.value.first, prefs.value.second)
            is Result.Failure -> prefs
        }

    private suspend fun loadEngine(): Result<SearchEngineUiState.Loaded, UiText> =
        when (val loaded = settings.load()) {
            is Result.Success -> loadEngineWithSource(settings.state.value)
            is Result.Failure -> Result.Failure(UiText.Literal(loaded.error))
        }

    suspend fun save(apiKey: String, useAsDefault: Boolean): Result<Unit, UiText> {
        val result = settings.saveEngine(engineId, apiKey, useAsDefault)
        if (result is Result.Success) {
            stateful.update { if (this is SearchEngineUiState.Loaded) copy(savedKey = "") else this }
        }
        return result
    }

    suspend fun delete(): Result<Unit, UiText> {
        if (adding) return Result.Failure(UiText.Literal(""))
        val result = settings.deleteEngine(engineId)
        if (result is Result.Success) {
            stateful.update { if (this is SearchEngineUiState.Loaded) copy(savedKey = "") else this }
        }
        return result
    }

    override fun onCleared() {
        stateful.update { if (this is SearchEngineUiState.Loaded) copy(savedKey = "") else this }
    }
}
