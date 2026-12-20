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
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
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

private fun deleteDetail(engineId: String, source: SearchState): Triple<Set<String>, String?, String> {
    val preferences = when (source) {
        is Readiness.Ready -> source.state.settings
        is Readiness.Partial -> source.state.settings
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val defaultEngine = (source as? Readiness.Ready)?.state?.defaultEngine
    val replacement = preferences?.providers?.firstOrNull { it.id != engineId }
    val detail = when {
        defaultEngine != engineId -> ""
        replacement == null -> " You will need to add an engine before searching again."
        else -> " ${replacement.displayName} will become the default search engine."
    }
    return Triple(preferences?.let(::searchEngineIds).orEmpty(), defaultEngine, "This removes the engine and its saved API key.$detail")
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
            val result = captureResult({ error ->
                (error as? IllegalArgumentException)?.message ?: "Could not load search engine settings."
            }) { loadEngine() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            stateful.update {
                when (result) {
                    is Result.Success -> result.value
                    is Result.Failure -> SearchEngineUiState.Failed(adding, result.error)
                }
            }
        }
    }

    private suspend fun loadEngine(): Result<SearchEngineUiState.Loaded, String> {
        settings.load().handleFailure { return Result.Failure(it) }
        val source = settings.state.value
        val (preferences, defaultEngine) = when (source) {
            is Readiness.Ready -> source.state.settings to source.state.defaultEngine
            is Readiness.Partial -> {
                val found = source.state.settings ?: return Result.Failure(source.state.error ?: "Could not load search engine settings.")
                found to null
            }
            Readiness.NotSetUp -> SearchSettings() to null
            Readiness.Loading -> return Result.Failure("Could not load search engine settings.")
        }
        val engine = settings.findEngine(engineId) ?: return Result.Failure("This search engine is unavailable.")
        val savedKey = if (adding || !engine.hasApiKey) "" else settings.readApiKey(engineId).getOrElse { return Result.Failure(it) }
        val ids = searchEngineIds(preferences)
        val savedDefault = defaultEngine == engineId || ids.isEmpty()
        val (_, _, description) = deleteDetail(engineId, source)
        return Result.Success(
            SearchEngineUiState.Loaded(engine, ids, defaultEngine, savedKey, savedDefault, engineId, adding, description)
        )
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
