package com.zoffl.mybot.ui.settings.searchengine

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.engines
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface SearchEngineDialog {
    data object None : SearchEngineDialog
    data object Discard : SearchEngineDialog
    data class Delete(val engineName: String) : SearchEngineDialog
}
enum class SearchEnginePhase { Loading, Editing, Saving, Completed }

data class SearchEngineUiState(val engine: SearchEngine? = null, val engineIds: Set<String> = emptySet(), val defaultEngine: String? = null,
    val apiKey: String = "", val useAsDefault: Boolean = false, val savedKey: String = "", val savedDefault: Boolean = false, val keyVisible: Boolean = false,
    val phase: SearchEnginePhase = SearchEnginePhase.Loading, val message: String? = null, val dialog: SearchEngineDialog = SearchEngineDialog.None, val engineId: String = "", val adding: Boolean = false,
    val deleteDescription: String = "")

val SearchEngineUiState.busy: Boolean
    get() = phase != SearchEnginePhase.Editing

val SearchEngineUiState.saving: Boolean
    get() = phase == SearchEnginePhase.Saving

val SearchEngineUiState.hasChanges: Boolean
    get() = apiKey != savedKey || useAsDefault != savedDefault

private data class SearchEngineEditState(
    val engine: SearchEngine? = null, val apiKey: String = "", val useAsDefault: Boolean = false,
    val savedKey: String = "", val savedDefault: Boolean = false, val keyVisible: Boolean = false,
    val phase: SearchEnginePhase = SearchEnginePhase.Loading, val message: String? = null,
    val dialog: SearchEngineDialog = SearchEngineDialog.None,
)

private fun SearchEngineEditState.clearDraft() =
    copy(apiKey = "", savedKey = "", useAsDefault = savedDefault, keyVisible = false, dialog = SearchEngineDialog.None)

private fun searchEngineState(source: SearchState, edit: SearchEngineEditState, engineId: String, adding: Boolean): SearchEngineUiState {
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
    return SearchEngineUiState(engine = edit.engine,
        engineIds = preferences?.engines.orEmpty(), defaultEngine = defaultEngine,
        apiKey = edit.apiKey, useAsDefault = edit.useAsDefault, savedKey = edit.savedKey, savedDefault = edit.savedDefault,
        keyVisible = edit.keyVisible, phase = edit.phase, message = edit.message, dialog = edit.dialog,
        engineId = engineId, adding = adding, deleteDescription = "This removes the engine and its saved API key.$deleteDetail")
}

class SearchEngineViewModel(private val settings: StoredWebSearch, savedState: SavedStateHandle) : ViewModel() {
    private val engineId = savedState.get<String>("engine-id")!!
    private val adding = savedState.get<Boolean>("adding")!!
    private val local = MutableStateFlow(SearchEngineEditState())
    val state: StateFlow<SearchEngineUiState> = combine(settings.state, local, ::project)
        .stateIn(viewModelScope, SharingStarted.Eagerly, project(settings.state.value, local.value))

    private fun project(source: SearchState, edit: SearchEngineEditState) = searchEngineState(source, edit, engineId, adding)
    private fun current() = project(settings.state.value, local.value)

    init {
        viewModelScope.launch {
            val result = captureResult({ error ->
                (error as? IllegalArgumentException)?.message ?: "Could not load search engine settings."
            }) { loadEngine() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            when (result) {
                is Result.Success -> local.value = result.value
                is Result.Failure -> local.update { it.copy(phase = SearchEnginePhase.Editing, message = result.error) }
            }
        }
    }

    private suspend fun loadEngine(): Result<SearchEngineEditState, String> {
        settings.load().handleFailure { return Result.Failure(it) }
        val (preferences, defaultEngine) = when (val source = settings.state.value) {
            is Readiness.Ready -> source.state.settings to source.state.defaultEngine
            is Readiness.Partial -> {
                val loaded = source.state.settings ?: return Result.Failure(source.state.error ?: "Could not load search engine settings.")
                loaded to null
            }
            Readiness.Loading, Readiness.NotSetUp -> return Result.Failure("Could not load search engine settings.")
        }
        val engine = settings.findEngine(engineId)
            ?: return Result.Failure("This search engine is unavailable.")
        val savedKey = if (adding || !engine.hasApiKey) "" else settings.readApiKey(engineId).getOrElse { return Result.Failure(it) }
        val savedDefault = defaultEngine == engineId || preferences.engines.isEmpty()
        return Result.Success(SearchEngineEditState(engine = engine, apiKey = savedKey, useAsDefault = savedDefault,
            savedKey = savedKey, savedDefault = savedDefault, phase = SearchEnginePhase.Editing))
    }

    fun editKey(value: String) { if (!current().busy) local.update { it.copy(apiKey = value, message = null) } }
    fun revealKey() { local.update { if (it.phase == SearchEnginePhase.Saving) it else it.copy(keyVisible = !it.keyVisible) } }
    fun selectDefault(value: Boolean) {
        if (!current().busy && current().defaultEngine != engineId && current().engineIds.isNotEmpty()) {
            local.update { it.copy(useAsDefault = value, message = null) }
        }
    }

    fun requestBack(onBack: () -> Unit) {
        val current = current()
        if (current.saving) return
        if (current.hasChanges) {
            local.update { it.copy(dialog = SearchEngineDialog.Discard) }
        } else { clear(); onBack() }
    }

    fun dismissDialog() { if (!current().saving) local.update { it.copy(dialog = SearchEngineDialog.None) } }
    fun discard(onBack: () -> Unit) { clear(); onBack() }
    fun requestDelete() {
        val current = current()
        val engine = current.engine ?: return
        if (!adding && !current.busy) local.update { it.copy(dialog = SearchEngineDialog.Delete(engine.displayName), message = null) }
    }

    fun save() {
        val current = current()
        if (current.busy || current.engine == null) return
        mutate { settings.saveEngine(engineId, current.apiKey, current.useAsDefault) }
    }

    fun delete() {
        val current = current()
        if (current.busy || adding || current.dialog !is SearchEngineDialog.Delete) return
        mutate { settings.deleteEngine(engineId) }
    }

    fun consumeCompletion() {
        if (current().phase == SearchEnginePhase.Completed) local.update { it.copy(phase = SearchEnginePhase.Editing) }
    }

    private fun mutate(action: suspend () -> Result<Unit, String>) {
        val previous = local.value
        if (previous.phase != SearchEnginePhase.Editing) return
        val saving = previous.copy(phase = SearchEnginePhase.Saving, message = null)
        if (!local.compareAndSet(previous, saving)) return
        viewModelScope.launch {
            val result = action()
            currentCoroutineContext().ensureActive()
            local.update { current ->
                if (current !== saving) current
                else when (result) {
                    is Result.Success -> current.clearDraft().copy(phase = SearchEnginePhase.Completed)
                    is Result.Failure -> current.copy(phase = SearchEnginePhase.Editing, message = result.error)
                }
            }
        }
    }

    fun clear() {
        local.update { it.clearDraft() }
    }

    override fun onCleared() { clear() }
}
