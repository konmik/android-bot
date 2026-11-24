package com.zoffl.mybot.app.ui.home

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface HomeState {
    data object Loading : HomeState
    data class Ready(val piVersion: String) : HomeState
    data object Unavailable : HomeState
}

class HomeViewModel(pi: PiGateway) : ViewModel() {
    private val mutableState = MutableStateFlow<HomeState>(HomeState.Loading)
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            mutableState.value = when (val version = pi.readVersion()) {
                is Result.Success -> HomeState.Ready(version.value)
                is Result.Failure -> {
                    Log.e("PiVersion", version.error)
                    HomeState.Unavailable
                }
            }
        }
    }
}
