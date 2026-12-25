package com.zoffl.android.bot.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Core architecture enforcement code, do not modify with agents.
 */

typealias Transform<T> = T.() -> T
typealias Update<T> = (transform: Transform<T>) -> Unit

interface Stateful<T> {
    val state: StateFlow<T>
    val update: Update<T>
}

// C = Combined state of dependencies
// S = State of the stateful component
fun <C, S> stateful(
    scope: CoroutineScope, // viewModelScope or a scope with Main.immediate
    initial: S, // createInitialState(depencency1.state.value, dependency2.state.value)
    reduce: S.(C) -> S, // must be pure
    combined: Flow<C>, // combine(depencency1.state, dependency2.state, ::createCombinedState)
): Stateful<S> {
    return object : Stateful<S> {

        val mutableState = MutableStateFlow(initial)

        override val state: StateFlow<S> = mutableState.asStateFlow()
        override val update: Update<S> = mutableState::update

        init {
            scope.launch {
                combined
                    .collectLatest { d ->
                        update { reduce(d) }
                    }
            }
        }
    }
}
