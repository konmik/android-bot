package com.zoffl.mybot.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.launch

class AppViewModel(
    private val readiness: SetupReadiness,
    settings: StoredWebSearch,
) : ViewModel() {
    val state = readiness.state

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }

    fun canOpenChat(): Boolean = readiness.canProceed()
}
