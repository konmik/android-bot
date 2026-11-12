package com.zoffl.mybot.utils.component

import com.zoffl.mybot.util.Update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class StatefulState<State : Any>(initialState: State) {
    private val mutableState = MutableStateFlow(initialState)
    val state: StateFlow<State> = mutableState.asStateFlow()
    val update: Update<State> = mutableState::update
}
