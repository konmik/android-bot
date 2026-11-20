package com.zoffl.mybot.ui.settings.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.launch

class SearchViewModel(private val settings: StoredWebSearch) : ViewModel() {
    val state = settings.state

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }
}
