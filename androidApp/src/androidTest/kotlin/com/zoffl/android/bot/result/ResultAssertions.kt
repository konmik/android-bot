package com.zoffl.android.bot.result

import com.zoffl.android.bot.util.Result


fun <T, E> Result<T, E>.assertSuccess(): T = when (this) {
    is Result.Success -> value
    is Result.Failure -> throw AssertionError("Expected Success, got Failure($error)")
}

fun <T, E> Result<T, E>.assertFailure(): E = when (this) {
    is Result.Success -> throw AssertionError("Expected Failure, got Success($value)")
    is Result.Failure -> error
}
