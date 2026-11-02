package com.zoffl.mybot.ui.settings.searchengine

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.utils.restartableLoadOperation

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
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

data class SearchEngineUiState(val engine: SearchEngine? = null, val engineIds: Set<String> = emptySet(), val engineNames: Map<String, String> = emptyMap(), val defaultEngine: String? = null,
    val apiKey: String = "", val useAsDefault: Boolean = false, val savedKey: String = "", val savedDefault: Boolean = false, val keyVisible: Boolean = false,
    val phase: SearchEnginePhase = SearchEnginePhase.Loading, val message: String? = null, val dialog: SearchEngineDialog = SearchEngineDialog.None, val engineId: String = "", val adding: Boolean = false) {
    val busy: Boolean get() = phase != SearchEnginePhase.Editing
    val saving: Boolean get() = phase == SearchEnginePhase.Saving
    val hasChanges: Boolean get() = apiKey != savedKey || useAsDefault != savedDefault
}

private data class SearchEngineEditState(
    val engine: SearchEngine? = null, val apiKey: String = "", val useAsDefault: Boolean = false,
    val savedKey: String = "", val savedDefault: Boolean = false, val keyVisible: Boolean = false,
    val phase: SearchEnginePhase = SearchEnginePhase.Loading, val message: String? = null,
    val dialog: SearchEngineDialog = SearchEngineDialog.None,
)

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
    return SearchEngineUiState(engine = edit.engine?.let { loaded -> preferences?.catalogue?.firstOrNull { it.id == engineId } ?: loaded },
        engineIds = preferences?.engines.orEmpty(), engineNames = preferences?.displayNames.orEmpty(), defaultEngine = defaultEngine,
        apiKey = edit.apiKey, useAsDefault = edit.useAsDefault, savedKey = edit.savedKey, savedDefault = edit.savedDefault,
        keyVisible = edit.keyVisible, phase = edit.phase, message = edit.message, dialog = edit.dialog,
        engineId = engineId, adding = adding)
}

class SearchEngineViewModel(private val settings: StoredWebSearch, savedState: SavedStateHandle) : ViewModel() {
    private val engineId = savedState.get<String>("engine-id")!!
    private val adding = savedState.get<Boolean>("adding")!!
    private val local = MutableStateFlow(SearchEngineEditState())
    val state: StateFlow<SearchEngineUiState> = combine(settings.state, local, ::project)
        .stateIn(viewModelScope, SharingStarted.Eagerly, project(settings.state.value, local.value))

    private fun project(source: SearchState, edit: SearchEngineEditState) = searchEngineState(source, edit, engineId, adding)
    private fun current() = project(settings.state.value, local.value)

    private val loadEngine = viewModelScope.restartableLoadOperation<SearchEngineEditState, String>(
        load = load@{
            settings.loadCatalogue().handleFailure { return@load Result.Failure(it) }
            val (preferences, defaultEngine) = when (val source = settings.state.value) {
                is Readiness.Ready -> source.state.settings to source.state.defaultEngine
                is Readiness.Partial -> (source.state.settings ?: return@load Result.Failure(source.state.error ?: "Could not load search engine settings.")) to null
                Readiness.Loading, Readiness.NotSetUp -> return@load Result.Failure("Could not load search engine settings.")
            }
            val engine = preferences.catalogue.firstOrNull { it.id == engineId }
                ?: return@load Result.Failure("This search engine is unavailable.")
            val savedKey = if (adding || !engine.hasApiKey) "" else settings.readApiKey(engineId).getOrElse { return@load Result.Failure(it) }
            val savedDefault = defaultEngine == engineId || preferences.engines.isEmpty()
            Result.Success(SearchEngineEditState(engine = engine, apiKey = savedKey, useAsDefault = savedDefault,
                savedKey = savedKey, savedDefault = savedDefault, phase = SearchEnginePhase.Editing))
        },
        exceptionToFailure = { error ->
            if (error is IllegalArgumentException) error.message ?: "Could not load search engine settings."
            else "Could not load search engine settings."
        },
        onResult = { result ->
            when (result) {
                is Result.Success -> local.value = result.value
                is Result.Failure -> local.update { it.copy(phase = SearchEnginePhase.Editing, message = result.error) }
            }
        },
    )

    init { reload() }

    fun reload() {
        if (current().saving) return
        local.update { it.copy(phase = SearchEnginePhase.Loading, message = null) }
        loadEngine()
    }

    fun editKey(value: String) { if (!current().busy) local.update { it.copy(apiKey = value, message = null) } }
    fun revealKey() { local.update { it.copy(keyVisible = !it.keyVisible) } }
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
        if (current().busy || adding || current().dialog !is SearchEngineDialog.Delete) return
        mutate { settings.deleteEngine(engineId) }
    }

    fun consumeCompletion() {
        if (current().phase == SearchEnginePhase.Completed) local.update { it.copy(phase = SearchEnginePhase.Editing) }
    }

    private fun mutate(action: suspend () -> Result<Unit, String>) {
        local.update { it.copy(phase = SearchEnginePhase.Saving, message = null) }
        viewModelScope.launch {
            action().handleFailure { local.update { state -> state.copy(phase = SearchEnginePhase.Editing, message = it) }; return@launch }
            clear()
            local.update { it.copy(phase = SearchEnginePhase.Completed) }
        }
    }

    fun clear() {
        local.update { it.copy(apiKey = "", savedKey = "", useAsDefault = it.savedDefault, keyVisible = false, dialog = SearchEngineDialog.None) }
    }

    override fun onCleared() { clear() }
}
