package com.zoffl.mybot.ui.settings.searchengine

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.utils.restartableLoadOperation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.search.WebSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class SearchEngineDialog { None, Discard, Delete }
enum class SearchEnginePhase { Loading, Editing, Saving, Completed }

data class SearchEngineUiState(val engine: SearchEngine? = null, val engineIds: Set<String> = emptySet(), val engineNames: Map<String, String> = emptyMap(), val defaultEngine: String? = null,
    val apiKey: String = "", val useAsDefault: Boolean = false, val savedKey: String = "", val savedDefault: Boolean = false, val keyVisible: Boolean = false,
    val phase: SearchEnginePhase = SearchEnginePhase.Loading, val message: String? = null, val dialog: SearchEngineDialog = SearchEngineDialog.None, val engineId: String = "", val adding: Boolean = false) {
    val busy: Boolean get() = phase != SearchEnginePhase.Editing
    val saving: Boolean get() = phase == SearchEnginePhase.Saving
    val hasChanges: Boolean get() = apiKey != savedKey || useAsDefault != savedDefault
}

class SearchEngineViewModel(private val settings: WebSearch, private val engineId: String, private val adding: Boolean) : ViewModel() {
    private val mutableState = MutableStateFlow(SearchEngineUiState(engineId = engineId, adding = adding))
    val state = mutableState.asStateFlow()

    private val loadEngine = viewModelScope.restartableLoadOperation<SearchEngineUiState, String>(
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
            Result.Success(SearchEngineUiState(engine = engine, engineIds = preferences.engines, engineNames = preferences.displayNames,
                defaultEngine = defaultEngine, apiKey = savedKey, useAsDefault = savedDefault, savedKey = savedKey, savedDefault = savedDefault,
                phase = SearchEnginePhase.Editing, engineId = engineId, adding = adding))
        },
        exceptionToFailure = { error ->
            if (error is IllegalArgumentException) error.message ?: "Could not load search engine settings."
            else "Could not load search engine settings."
        },
        onResult = { result ->
            when (result) {
                is Result.Success -> mutableState.value = result.value
                is Result.Failure -> mutableState.update { it.copy(phase = SearchEnginePhase.Editing, message = result.error) }
            }
        },
    )

    init { reload() }

    fun reload() {
        if (state.value.saving) return
        mutableState.update { it.copy(phase = SearchEnginePhase.Loading, message = null) }
        loadEngine()
    }

    fun editKey(value: String) { if (!state.value.busy) mutableState.update { it.copy(apiKey = value, message = null) } }
    fun revealKey() { mutableState.update { it.copy(keyVisible = !it.keyVisible) } }
    fun selectDefault(value: Boolean) {
        if (!state.value.busy && state.value.defaultEngine != engineId && state.value.engineIds.isNotEmpty()) {
            mutableState.update { it.copy(useAsDefault = value, message = null) }
        }
    }

    fun requestBack(onBack: () -> Unit) {
        val current = state.value
        if (current.saving) return
        if (current.hasChanges) {
            mutableState.update { it.copy(dialog = SearchEngineDialog.Discard) }
        } else { clear(); onBack() }
    }

    fun dismissDialog() { if (!state.value.saving) mutableState.update { it.copy(dialog = SearchEngineDialog.None) } }
    fun discard(onBack: () -> Unit) { clear(); onBack() }
    fun requestDelete() { if (!adding && !state.value.busy) mutableState.update { it.copy(dialog = SearchEngineDialog.Delete, message = null) } }

    fun save() {
        val current = state.value
        if (current.busy || current.engine == null) return
        mutate { settings.saveEngine(engineId, current.apiKey, current.useAsDefault) }
    }

    fun delete() {
        if (state.value.busy || adding || state.value.dialog != SearchEngineDialog.Delete) return
        mutate { settings.deleteEngine(engineId) }
    }

    fun consumeCompletion() {
        if (state.value.phase == SearchEnginePhase.Completed) mutableState.update { it.copy(phase = SearchEnginePhase.Editing) }
    }

    private fun mutate(action: suspend () -> Result<Unit, String>) {
        mutableState.update { it.copy(phase = SearchEnginePhase.Saving, message = null) }
        viewModelScope.launch {
            try {
                action().handleFailure { mutableState.update { state -> state.copy(phase = SearchEnginePhase.Editing, message = it) }; return@launch }
                clear()
                mutableState.update { it.copy(phase = SearchEnginePhase.Completed) }
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IllegalArgumentException) { mutableState.update { it.copy(phase = SearchEnginePhase.Editing, message = error.message) } }
            catch (_: Exception) { mutableState.update { it.copy(phase = SearchEnginePhase.Editing, message = "Could not save search engine settings.") } }
        }
    }

    fun clear() {
        mutableState.update { it.copy(apiKey = "", savedKey = "", useAsDefault = it.savedDefault, keyVisible = false, dialog = SearchEngineDialog.None) }
    }

    override fun onCleared() { clear() }
}
