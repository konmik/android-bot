package com.zoffl.mybot.ui.settings.searchengine

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.engines
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchEngineUiState(
    val engine: SearchEngine? = null,
    val engineIds: Set<String> = emptySet(),
    val defaultEngine: String? = null,
    val savedKey: String = "",
    val savedDefault: Boolean = false,
    val loading: Boolean = true,
    val loadError: String? = null,
    val engineId: String = "",
    val adding: Boolean = false,
    val deleteDescription: String = "",
)

private data class SearchEngineLoadState(
    val engine: SearchEngine? = null,
    val savedKey: String = "",
    val savedDefault: Boolean = false,
    val loading: Boolean = true,
    val loadError: String? = null,
)

private fun searchEngineState(
    source: SearchState,
    loaded: SearchEngineLoadState,
    engineId: String,
    adding: Boolean,
): SearchEngineUiState {
    val preferences = when (source) {
        is Readiness.Ready -> source.state.settings
        is Readiness.Partial -> source.state.settings
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val defaultEngine = when (source) {
        is Readiness.Ready -> source.state.defaultEngine
        is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> null
    }
    val replacement = preferences?.providers?.firstOrNull { it.id != engineId }
    val deleteDetail = when {
        defaultEngine != engineId -> ""
        replacement == null -> " You will need to add an engine before searching again."
        else -> " ${replacement.displayName} will become the default search engine."
    }
    return SearchEngineUiState(
        engine = loaded.engine,
        engineIds = preferences?.engines.orEmpty(),
        defaultEngine = defaultEngine,
        savedKey = loaded.savedKey,
        savedDefault = loaded.savedDefault,
        loading = loaded.loading,
        loadError = loaded.loadError,
        engineId = engineId,
        adding = adding,
        deleteDescription = "This removes the engine and its saved API key.$deleteDetail",
    )
}

class SearchEngineViewModel(private val settings: StoredWebSearch, savedState: SavedStateHandle) : ViewModel() {
    private val engineId = savedState.get<String>("engine-id")!!
    private val adding = savedState.get<Boolean>("adding")!!
    private val loaded = MutableStateFlow(SearchEngineLoadState())
    private val mutableState = MutableStateFlow(project(settings.state.value, loaded.value))
    val state: StateFlow<SearchEngineUiState> = mutableState.asStateFlow()

    private fun project(source: SearchState, current: SearchEngineLoadState) =
        searchEngineState(source, current, engineId, adding)

    init {
        viewModelScope.launch {
            combine(settings.state, loaded, ::project).collect { mutableState.value = it }
        }
        viewModelScope.launch {
            val result = captureResult({ error ->
                (error as? IllegalArgumentException)?.message ?: "Could not load search engine settings."
            }) { loadEngine() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            when (result) {
                is Result.Success -> loaded.value = result.value
                is Result.Failure -> loaded.update { it.copy(loading = false, loadError = result.error) }
            }
        }
    }

    private suspend fun loadEngine(): Result<SearchEngineLoadState, String> {
        settings.load().handleFailure { return Result.Failure(it) }
        val (preferences, defaultEngine) = when (val source = settings.state.value) {
            is Readiness.Ready -> source.state.settings to source.state.defaultEngine
            is Readiness.Partial -> {
                val found = source.state.settings ?: return Result.Failure(source.state.error ?: "Could not load search engine settings.")
                found to null
            }
            Readiness.Loading, Readiness.NotSetUp -> return Result.Failure("Could not load search engine settings.")
        }
        val engine = settings.findEngine(engineId)
            ?: return Result.Failure("This search engine is unavailable.")
        val savedKey = if (adding || !engine.hasApiKey) "" else settings.readApiKey(engineId).getOrElse { return Result.Failure(it) }
        val savedDefault = defaultEngine == engineId || preferences.engines.isEmpty()
        return Result.Success(
            SearchEngineLoadState(
                engine = engine,
                savedKey = savedKey,
                savedDefault = savedDefault,
                loading = false,
            ),
        )
    }

    suspend fun save(apiKey: String, useAsDefault: Boolean): Result<Unit, String> {
        val current = loaded.value
        if (current.loading || current.engine == null) return Result.Failure("")
        val result = settings.saveEngine(engineId, apiKey, useAsDefault)
        if (result is Result.Success) loaded.update { it.copy(savedKey = "") }
        return result
    }

    suspend fun delete(): Result<Unit, String> {
        val current = loaded.value
        if (current.loading || adding || current.engine == null) return Result.Failure("")
        val result = settings.deleteEngine(engineId)
        if (result is Result.Success) loaded.update { it.copy(savedKey = "") }
        return result
    }

    override fun onCleared() {
        loaded.update { it.copy(savedKey = "") }
        mutableState.update { it.copy(savedKey = "") }
    }
}
