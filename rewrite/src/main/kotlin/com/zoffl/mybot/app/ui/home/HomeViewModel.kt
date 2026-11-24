package com.zoffl.mybot.app.ui.home

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiHost
import com.zoffl.mybot.app.gateway.PiHostState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface HomeState {
    data object Loading : HomeState
    data class Ready(val session: PiSessionState) : HomeState
    data object Unavailable : HomeState
}

class HomeViewModel(pi: PiGateway, host: PiHost) : ViewModel() {
    private val queryState = MutableStateFlow<HomeState>(HomeState.Loading)
    val state = combine(host.state, queryState, ::homeState).stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        homeState(host.state.value, queryState.value),
    )

    init {
        viewModelScope.launch {
            queryState.value = when (val session = pi.getSessionState()) {
                is Result.Success -> HomeState.Ready(session.value)
                is Result.Failure -> {
                    Log.e("PiSession", session.error)
                    HomeState.Unavailable
                }
            }
        }
    }
}

private fun homeState(hostState: PiHostState, queryState: HomeState): HomeState =
    if (hostState is PiHostState.Unavailable) HomeState.Unavailable else queryState
