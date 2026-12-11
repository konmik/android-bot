package com.zoffl.mybot.stateful

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class AppVisibilityState(val visible: Boolean = false, val revision: Long = 0L)

class AppVisibility {
    private val mutableState = MutableStateFlow(AppVisibilityState())
    val state = mutableState.asStateFlow()

    fun setVisible(visible: Boolean) {
        mutableState.update { current ->
            if (current.visible == visible) current
            else current.copy(visible = visible, revision = current.revision + 1L)
        }
    }
}
