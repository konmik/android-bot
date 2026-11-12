package com.zoffl.mybot.utils.component

import com.zoffl.mybot.util.Update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

interface Component

interface StatefulComponent<out State : Any> : Component {
    val state: StateFlow<State>
}

abstract class StatefulComponentBase<State : Any>(initialState: () -> State) : StatefulComponent<State> {

    private val mutableState = MutableStateFlow(initialState())
    final override val state: StateFlow<State> = mutableState.asStateFlow()

    val update: Update<State> = { transform -> mutableState.update { it.transform() } }
}
