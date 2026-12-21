package com.zoffl.mybot.ui.settings.searchengine

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.searchEngineIds
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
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
        val deleteDescription: String,
    ) : SearchEngineUiState

    data class Failed(val adding: Boolean, val error: String) : SearchEngineUiState
}

val SearchEngineUiState.adding: Boolean
    get() = when (this) {
        is SearchEngineUiState.Loading -> adding
        is SearchEngineUiState.Loaded -> adding
        is SearchEngineUiState.Failed -> adding
    }

private fun searchPreferencesOf(source: SearchState): SearchSettings? = when (source) {
    is Readiness.Ready -> source.state.settings
    is Readiness.Partial -> source.state.settings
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

private fun deleteSuffix(
    engineId: String,
    defaultEngine: String?,
    replacement: SearchEngine?,
): String = when {
    defaultEngine != engineId -> ""
    replacement == null -> " You will need to add an engine before searching again."
    else -> " ${replacement.displayName} will become the default search engine."
}

private fun engineIdsOf(preferences: SearchSettings?): Set<String> =
    if (preferences == null) emptySet() else searchEngineIds(preferences)

private fun deleteDetail(engineId: String, source: SearchState): Triple<Set<String>, String?, String> {
    val preferences = searchPreferencesOf(source)
    val defaultEngine = defaultEngineOf(source)
    val replacement = replacementEngineOf(preferences, engineId)
    val detail = deleteSuffix(engineId, defaultEngine, replacement)
    return Triple(engineIdsOf(preferences), defaultEngine, "This removes the engine and its saved API key.$detail")
}

private fun loadSearchSettingsError(error: String?): String =
    error ?: "Could not load search engine settings."

private fun partialPreferencesResult(
    settings: SearchSettings?,
    error: String?,
): Result<Pair<SearchSettings, String?>, String> = if (settings != null) {
    Result.Success(settings to null)
} else {
    Result.Failure(loadSearchSettingsError(error))
}

private fun resolveLoadedPreferences(source: SearchState): Result<Pair<SearchSettings, String?>, String> = when (source) {
    is Readiness.Ready -> Result.Success(source.state.settings to source.state.defaultEngine)
    is Readiness.Partial -> partialPreferencesResult(source.state.settings, source.state.error)
    Readiness.NotSetUp -> Result.Success(SearchSettings() to null)
    Readiness.Loading -> Result.Failure("Could not load search engine settings.")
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

    private suspend fun loadEngineSafely(): Result<SearchEngineUiState.Loaded, String> = try {
        loadEngine()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(loadExceptionMessage(error))
    }

    private fun loadExceptionMessage(error: Exception): String =
        if (error is IllegalArgumentException) loadSearchSettingsError(error.message)
        else "Could not load search engine settings."

    private fun loadedOrFailedState(result: Result<SearchEngineUiState.Loaded, String>): SearchEngineUiState =
        if (result is Result.Success) result.value
        else SearchEngineUiState.Failed(adding, (result as Result.Failure).error)

    private suspend fun readSavedKey(engine: SearchEngine): Result<String, String> {
        if (adding || !engine.hasApiKey) return Result.Success("")
        return settings.readApiKey(engineId)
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
    ): Result<SearchEngineUiState.Loaded, String> = when (val keyResult = readSavedKey(engine)) {
        is Result.Success -> Result.Success(buildLoadedState(source, preferences, defaultEngine, engine, keyResult.value))
        is Result.Failure -> keyResult
    }

    private suspend fun loadEngineDetails(
        source: SearchState,
        preferences: SearchSettings,
        defaultEngine: String?,
    ): Result<SearchEngineUiState.Loaded, String> {
        val engine = settings.findEngine(engineId) ?: return Result.Failure("This search engine is unavailable.")
        return loadSavedKeyAndBuild(source, preferences, defaultEngine, engine)
    }

    private suspend fun loadEngineWithSource(source: SearchState): Result<SearchEngineUiState.Loaded, String> =
        when (val prefs = resolveLoadedPreferences(source)) {
            is Result.Success -> loadEngineDetails(source, prefs.value.first, prefs.value.second)
            is Result.Failure -> prefs
        }

    private suspend fun loadEngine(): Result<SearchEngineUiState.Loaded, String> =
        when (val loaded = settings.load()) {
            is Result.Success -> loadEngineWithSource(settings.state.value)
            is Result.Failure -> loaded
        }

    suspend fun save(apiKey: String, useAsDefault: Boolean): Result<Unit, String> {
        val result = settings.saveEngine(engineId, apiKey, useAsDefault)
        if (result is Result.Success) {
            stateful.update { if (this is SearchEngineUiState.Loaded) copy(savedKey = "") else this }
        }
        return result
    }

    suspend fun delete(): Result<Unit, String> {
        if (adding) return Result.Failure("")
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
