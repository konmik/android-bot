package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainUiState(val appState: AppState, val searchError: String? = null) {
    val showSearchSetup: Boolean
        get() = if (appState.searchSettings.loaded) appState.searchSettings.defaultEngine == null else searchError != null
}

class MainViewModel(service: AppStateService, settings: WebSearch) : ViewModel() {
    private val mutableState = MutableStateFlow(MainUiState(service.state.value))
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            service.state.collect { appState ->
                mutableState.update { it.copy(appState = appState, searchError = it.searchError.takeUnless { appState.searchSettings.loaded }) }
            }
        }
        viewModelScope.launch {
            try {
                settings.load().handleFailure { mutableState.update { it.copy(searchError = "Could not load search settings.") } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.update { it.copy(searchError = "Could not load search settings.") }
            }
        }
    }
}
