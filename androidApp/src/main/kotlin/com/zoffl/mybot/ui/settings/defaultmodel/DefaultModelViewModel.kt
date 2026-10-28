package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel

internal class DefaultModelViewModel : ViewModel() {
    var search by mutableStateOf("")
        private set

    fun editSearch(value: String) { search = value }
    fun query(scope: String?, action: ModelQuery) { action(search, scope) }
    fun reset() { search = "" }
}
