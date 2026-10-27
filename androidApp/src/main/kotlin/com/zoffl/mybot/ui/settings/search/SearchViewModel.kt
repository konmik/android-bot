package com.zoffl.mybot.ui.settings.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.search.SearchSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class SearchUiState(
    val preferences: SearchPreferences = SearchPreferences(),
    val keyChanges: Map<String, String> = emptyMap(),
    val busy: Boolean = true,
    val message: String? = null,
)

internal class SearchViewModel(private val settings: SearchSettings) : ViewModel() {
    private val mutableState = MutableStateFlow(SearchUiState())
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                mutableState.update { it.copy(preferences = settings.load()) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableState.update { it.copy(message = "Could not load search settings.") } }
            finally { mutableState.update { it.copy(busy = false) } }
        }
    }

    fun select(engine: SearchEngine, enabled: Boolean) {
        mutableState.update { current ->
            if (current.busy) current else current.copy(preferences = current.preferences.copy(
                engines = if (enabled) current.preferences.engines + engine.id else current.preferences.engines - engine.id,
            ), message = null)
        }
    }

    fun editKey(engine: SearchEngine, value: String) {
        mutableState.update { current -> if (current.busy) current else current.copy(keyChanges = current.keyChanges + (engine.id to value), message = null) }
    }

    fun save() {
        val draft = state.value
        if (draft.busy) return
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try {
                val preferences = settings.save(draft.preferences.engines, draft.keyChanges)
                mutableState.update { it.copy(preferences = preferences, keyChanges = emptyMap(), message = "Search settings saved.") }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: IllegalArgumentException) { mutableState.update { it.copy(message = error.message) } }
            catch (_: Exception) { mutableState.update { it.copy(message = "Could not save search settings.") } }
            finally { mutableState.update { it.copy(busy = false) } }
        }
    }
}
