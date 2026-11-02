package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.result.handleFailure
import kotlinx.coroutines.launch
import com.zoffl.mybot.stateful.settings.ProviderSession

class ProvidersViewModel(private val session: ProviderSession) : ViewModel() {
    val state = session.state

    fun retry() {
        viewModelScope.launch { session.load().handleFailure { return@launch } }
    }
}
