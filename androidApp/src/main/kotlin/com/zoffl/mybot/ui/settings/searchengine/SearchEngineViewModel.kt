package com.zoffl.mybot.ui.settings.searchengine

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.search.WebSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class SearchEngineDialog { None, Discard, Delete }

internal data class SearchEngineUiState(val engine: SearchEngine? = null, val preferences: SearchPreferences = SearchPreferences(),
    val apiKey: String = "", val useAsDefault: Boolean = false, val keyVisible: Boolean = false,
    val busy: Boolean = true, val message: String? = null, val dialog: SearchEngineDialog = SearchEngineDialog.None)

internal class SearchEngineViewModel(private val settings: WebSearch, val engineId: String, val adding: Boolean) : ViewModel() {
    private val mutableState = MutableStateFlow(SearchEngineUiState())
    val state = mutableState.asStateFlow()
    private var savedKey = ""
    private var savedDefault = false

    init { reload() }

    fun reload() {
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                val preferences = settings.loadCatalogue()
                val engine = preferences.catalogue.firstOrNull { it.id == engineId }
                    ?: throw IllegalArgumentException("This search engine is unavailable.")
                savedKey = if (adding || !engine.hasApiKey) "" else settings.readApiKey(engineId)
                savedDefault = preferences.defaultEngine == engineId || preferences.engines.isEmpty()
                mutableState.value = SearchEngineUiState(engine, preferences, savedKey, savedDefault, busy = false)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IllegalArgumentException) { mutableState.update { it.copy(busy = false, message = error.message) } }
            catch (_: Exception) { mutableState.update { it.copy(busy = false, message = "Could not load search engine settings.") } }
        }
    }

    fun editKey(value: String) { if (!state.value.busy) mutableState.update { it.copy(apiKey = value, message = null) } }
    fun revealKey() { mutableState.update { it.copy(keyVisible = !it.keyVisible) } }
    fun selectDefault(value: Boolean) {
        if (!state.value.busy && state.value.preferences.defaultEngine != engineId && state.value.preferences.engines.isNotEmpty()) {
            mutableState.update { it.copy(useAsDefault = value, message = null) }
        }
    }

    fun requestBack(onBack: () -> Unit) {
        val current = state.value
        if (current.busy) return
        if (current.apiKey != savedKey || current.useAsDefault != savedDefault) {
            mutableState.update { it.copy(dialog = SearchEngineDialog.Discard) }
        } else { clear(); onBack() }
    }

    fun dismissDialog() { if (!state.value.busy) mutableState.update { it.copy(dialog = SearchEngineDialog.None) } }
    fun discard(onBack: () -> Unit) { clear(); onBack() }
    fun requestDelete() { if (!adding && !state.value.busy) mutableState.update { it.copy(dialog = SearchEngineDialog.Delete, message = null) } }

    fun save(onSaved: () -> Unit) {
        val current = state.value
        if (current.busy || current.engine == null) return
        mutate(onSaved) { settings.saveEngine(engineId, current.apiKey, current.useAsDefault) }
    }

    fun delete(onSaved: () -> Unit) {
        if (state.value.busy || adding || state.value.dialog != SearchEngineDialog.Delete) return
        mutate(onSaved) { settings.deleteEngine(engineId) }
    }

    private fun mutate(onSaved: () -> Unit, action: suspend () -> Unit) {
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try { action(); clear(); onSaved() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IllegalArgumentException) { mutableState.update { it.copy(busy = false, message = error.message) } }
            catch (_: Exception) { mutableState.update { it.copy(busy = false, message = "Could not save search engine settings.") } }
        }
    }

    fun clear() {
        savedKey = ""
        mutableState.update { it.copy(apiKey = "", keyVisible = false, dialog = SearchEngineDialog.None) }
    }

    override fun onCleared() { clear() }
}
