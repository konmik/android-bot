package com.zoffl.mybot.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class AppUiState(val canOpenChat: Boolean = false)

class AppViewModel(
    private val readiness: SetupReadiness,
    settings: StoredWebSearch,
) : ViewModel() {
    val state: StateFlow<AppUiState> = combine(readiness.state) { (setup) -> presentation(setup) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, presentation(readiness.state.value))

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }

    fun canOpenChat(): Boolean = readiness.canProceed()

    private fun presentation(setup: SetupStatus): AppUiState = AppUiState(canOpenChat = setup is SetupReady)
}
