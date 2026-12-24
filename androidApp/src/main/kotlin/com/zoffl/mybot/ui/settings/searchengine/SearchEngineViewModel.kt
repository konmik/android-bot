package com.zoffl.mybot.ui.settings.searchengine

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.LoadedSearchEngine
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.replacementSearchEngine
import com.zoffl.mybot.stateful.search.searchEngineIds
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

sealed interface DefaultEngineState {
    data object CurrentDefault : DefaultEngineState
    data object FirstEngine : DefaultEngineState
    data object Selectable : DefaultEngineState
    data object Unavailable : DefaultEngineState
}

sealed interface SearchEngineStatus {
    data class Editing(
        val saveError: UiText? = null,
        val deleteError: UiText? = null,
    ) : SearchEngineStatus
    data object Saving : SearchEngineStatus
    data object Deleting : SearchEngineStatus
    data object Completed : SearchEngineStatus
    data object Finished : SearchEngineStatus
}

sealed interface SearchEngineUiState {
    data object Loading : SearchEngineUiState

    data class Loaded(
        val engine: SearchEngine,
        val savedKey: String,
        val defaultState: DefaultEngineState,
        val deleteDescription: UiText? = null,
        val status: SearchEngineStatus = SearchEngineStatus.Editing(),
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
    is Readiness.Ready -> when {
        source.state.defaultEngine == engineId -> DefaultEngineState.CurrentDefault
        searchEngineIds(source.state.settings).isEmpty() -> DefaultEngineState.FirstEngine
        else -> DefaultEngineState.Selectable
    }
    is Readiness.Partial -> when (val partial = source.state) {
        is SearchSetupState.NeedsDefault ->
            if (searchEngineIds(partial.settings).isEmpty()) DefaultEngineState.FirstEngine else DefaultEngineState.Selectable
        is SearchSetupState.Failed -> DefaultEngineState.Unavailable
    }
}

private fun resolveDeleteDescription(
    engineId: String,
    adding: Boolean,
    source: SearchState,
): UiText? {
    if (adding) return null
    val settingsAndDefault: Pair<SearchSettings, String?> = when (source) {
        is Readiness.Ready -> source.state.settings to source.state.defaultEngine
        is Readiness.Partial -> when (val partial = source.state) {
            is SearchSetupState.NeedsDefault -> partial.settings to null
            is SearchSetupState.Failed -> return null
        }
        Readiness.Loading, Readiness.NotSetUp -> return null
    }
    val (preferences, defaultEngine) = settingsAndDefault
    val replacement = replacementSearchEngine(preferences, engineId)
    val hasSavedKey = engineId in preferences.configuredKeys
    return deleteDescriptionText(engineId, defaultEngine, replacement, hasSavedKey)
}

private fun loadExceptionMessage(error: Exception): UiText =
    if (error is IllegalArgumentException && error.message != null) UiText.Literal(error.message!!)
    else UiText.Resource(R.string.search_engine_error_load)

class SearchEngineViewModel(private val settings: StoredWebSearch, savedState: SavedStateHandle) : ViewModel() {
    private val engineId = savedState.get<String>("engine-id")!!
    private val adding = savedState.get<Boolean>("adding")!!
    private val actionGate = Mutex()
    private val stateful: Stateful<SearchEngineUiState> = stateful(
        scope = viewModelScope,
        initial = SearchEngineUiState.Loading,
        reduce = { source ->
            if (this is SearchEngineUiState.Loaded) {
                copy(
                    defaultState = resolveDefaultState(engine.id, source),
                    deleteDescription = resolveDeleteDescription(engine.id, adding, source),
                )
            } else {
                this
            }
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
        val source = settings.state.value
        stateful.update {
            when (result) {
                is Result.Success -> SearchEngineUiState.Loaded(
                    engine = result.value.engine,
                    savedKey = result.value.apiKey,
                    defaultState = resolveDefaultState(result.value.engine.id, source),
                    deleteDescription = resolveDeleteDescription(result.value.engine.id, adding, source),
                )
                is Result.Failure -> SearchEngineUiState.Failed(result.error)
            }
        }
    }

    private suspend fun loadEngineSafely(): Result<LoadedSearchEngine, UiText> = try {
        settings.loadEngine(engineId, includeApiKey = !adding)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(loadExceptionMessage(error))
    }

    fun clearSaveError() {
        stateful.update {
            if (this is SearchEngineUiState.Loaded && status is SearchEngineStatus.Editing && status.saveError != null) {
                copy(status = status.copy(saveError = null))
            } else {
                this
            }
        }
    }

    fun clearDeleteError() {
        stateful.update {
            if (this is SearchEngineUiState.Loaded && status is SearchEngineStatus.Editing && status.deleteError != null) {
                copy(status = status.copy(deleteError = null))
            } else {
                this
            }
        }
    }

    fun acknowledgeCompleted() {
        stateful.update {
            if (this is SearchEngineUiState.Loaded && status is SearchEngineStatus.Completed) {
                copy(status = SearchEngineStatus.Finished)
            } else {
                this
            }
        }
    }

    fun submitSave(apiKey: String, useAsDefault: Boolean) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            save(apiKey, useAsDefault)
        }
    }

    fun submitDelete() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            delete()
        }
    }

    suspend fun save(apiKey: String, useAsDefault: Boolean): Result<Unit, UiText> = runMutation(
        inProgress = SearchEngineStatus.Saving,
        onFailure = { SearchEngineStatus.Editing(saveError = it) },
        operation = { settings.saveEngine(engineId, apiKey, useAsDefault) },
    )

    suspend fun delete(): Result<Unit, UiText> {
        if (adding) return Result.Failure(UiText.Resource(R.string.search_engine_error_unavailable))
        return runMutation(
            inProgress = SearchEngineStatus.Deleting,
            onFailure = { SearchEngineStatus.Editing(deleteError = it) },
            operation = { settings.deleteEngine(engineId) },
        )
    }

    private suspend fun runMutation(
        inProgress: SearchEngineStatus,
        onFailure: (UiText) -> SearchEngineStatus.Editing,
        operation: suspend () -> Result<Unit, UiText>,
    ): Result<Unit, UiText> {
        currentCoroutineContext().ensureActive()
        if (!actionGate.tryLock()) {
            return Result.Failure(UiText.Resource(R.string.search_settings_error_save))
        }
        var launched = false
        try {
            val current = state.value
            if (current !is SearchEngineUiState.Loaded) {
                val error = if (current is SearchEngineUiState.Failed) current.error
                else UiText.Resource(R.string.search_engine_error_unavailable)
                return Result.Failure(error)
            }
            if (current.status !is SearchEngineStatus.Editing) {
                return Result.Failure(UiText.Resource(R.string.search_settings_error_save))
            }
            var outcome: Result<Unit, UiText> = Result.Failure(UiText.Resource(R.string.search_settings_error_save))
            val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                try {
                    stateful.update {
                        if (this is SearchEngineUiState.Loaded && status is SearchEngineStatus.Editing) {
                            copy(status = inProgress)
                        } else {
                            this
                        }
                    }
                    val result = operation()
                    outcome = result
                    stateful.update {
                        if (this is SearchEngineUiState.Loaded && status == inProgress) {
                            when (result) {
                                is Result.Success -> copy(savedKey = "", status = SearchEngineStatus.Completed)
                                is Result.Failure -> copy(status = onFailure(result.error))
                            }
                        } else {
                            this
                        }
                    }
                } finally {
                    stateful.update {
                        if (this is SearchEngineUiState.Loaded && status == inProgress) {
                            copy(status = SearchEngineStatus.Editing())
                        } else {
                            this
                        }
                    }
                    actionGate.unlock()
                }
            }
            job.join()
            if (job.isCancelled) throw CancellationException("Search engine mutation was cancelled.")
            return outcome
        } finally {
            if (!launched) actionGate.unlock()
        }
    }

    override fun onCleared() {
        stateful.update { if (this is SearchEngineUiState.Loaded) copy(savedKey = "") else this }
    }
}
