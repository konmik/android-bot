package com.zoffl.mybot.app.util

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

// C = CombinedDependenciesState, S = State
fun <C, S> stateful(
    scope: CoroutineScope,
    initial: S,
    reduce: S.(C) -> S,
    combined: Flow<C>,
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
