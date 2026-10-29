package com.zoffl.mybot.ui.settings.searchcatalogue

import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchCatalogueUiState(val preferences: SearchPreferences = SearchPreferences(), val query: String = "",
    val busy: Boolean = true, val message: String? = null)

class SearchCatalogueViewModel(private val settings: WebSearch, service: AppStateService) : ViewModel() {
    private val mutableState = MutableStateFlow(SearchCatalogueUiState(preferences = service.state.value.searchSettings,
        busy = !service.state.value.searchSettings.loaded || !service.state.value.searchSettings.catalogueLoaded))
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            service.state.map { it.searchSettings }.distinctUntilChanged().collect { preferences ->
                mutableState.update { it.copy(preferences = preferences) }
            }
        }
        if (!state.value.preferences.loaded || !state.value.preferences.catalogueLoaded) reload()
    }

    fun editQuery(query: String) { mutableState.update { it.copy(query = query) } }

    fun reload() {
        mutableState.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            try { settings.loadCatalogue().handleFailure { mutableState.update { it.copy(message = "Could not load search engines.") }; return@launch } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableState.update { it.copy(message = "Could not load search engines.") } }
            finally { mutableState.update { it.copy(busy = false) } }
        }
    }
}
