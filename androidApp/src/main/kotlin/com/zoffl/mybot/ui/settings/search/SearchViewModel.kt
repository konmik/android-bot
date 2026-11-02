package com.zoffl.mybot.ui.settings.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.stateful.search.WebSearch
import kotlinx.coroutines.launch

class SearchViewModel(private val settings: WebSearch) : ViewModel() {
    val state = settings.state

    init {
        if (state.value == Readiness.Loading) reload()
    }

    fun reload() {
        viewModelScope.launch { settings.load().handleFailure { } }
    }
}
