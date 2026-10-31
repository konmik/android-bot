package com.zoffl.mybot.readiness

sealed interface Readiness<out T> {
    data object Loading : Readiness<Nothing>
    data object NotSetUp : Readiness<Nothing>
    data class Ready<T>(val state: T) : Readiness<T>
}
