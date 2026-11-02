package com.zoffl.mybot.ui.settings.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.launch

class SearchViewModel(private val settings: StoredWebSearch) : ViewModel() {
    val state = settings.state

    init {
        if (state.value == Readiness.Loading) reload()
    }

    fun reload() {
        viewModelScope.launch { settings.load().handleFailure { } }
    }
}
