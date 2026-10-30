package com.zoffl.mybot.ui.settings.search

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.utils.restartableLoadOperation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchUiState(val preferences: SearchPreferences = SearchPreferences(), val busy: Boolean = true, val message: String? = null)

class SearchViewModel(private val settings: WebSearch, service: AppStateService) : ViewModel() {
    private val mutableState = MutableStateFlow(SearchUiState(preferences = service.state.value.searchSettings,
        busy = !service.state.value.searchSettings.loaded))
    val state = mutableState.asStateFlow()

    private val loadSettings = viewModelScope.restartableLoadOperation(
        load = settings::load,
        exceptionToFailure = { "Could not load search settings." },
        onResult = { result ->
            mutableState.update { current ->
                when (result) {
                    is Result.Success -> current.copy(preferences = result.value, busy = false)
                    is Result.Failure -> current.copy(message = "Could not load search settings.", busy = false)
                }
            }
        },
    )

    init {
        viewModelScope.launch {
            service.state.map { it.searchSettings }.distinctUntilChanged().collect { preferences ->
                mutableState.update { it.copy(preferences = preferences) }
            }
        }
        if (!state.value.preferences.loaded) reload()
    }

    fun reload() {
        mutableState.update { it.copy(busy = true, message = null) }
        loadSettings()
    }
}
