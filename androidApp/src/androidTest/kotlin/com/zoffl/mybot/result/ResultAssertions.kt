package com.zoffl.mybot.result

import kotlin.IgnorableReturnValue

@IgnorableReturnValue
fun <T, E> Result<T, E>.assertSuccess(): T = when (this) {
    is Result.Success -> value
    is Result.Failure -> throw AssertionError("Expected Success, got Failure($error)")
}

@IgnorableReturnValue
fun <T, E> Result<T, E>.assertFailure(): E = when (this) {
    is Result.Success -> throw AssertionError("Expected Failure, got Success($value)")
    is Result.Failure -> error
}
