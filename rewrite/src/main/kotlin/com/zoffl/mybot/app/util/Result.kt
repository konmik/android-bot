package com.zoffl.mybot.app.util

import kotlin.coroutines.cancellation.CancellationException

sealed class Result<out T, out E> private constructor() {
    data class Success<T>(val value: T) : Result<T, Nothing>()
    data class Failure<E>(val error: E) : Result<Nothing, E>()
}

fun <T, E> Result<T, E>.getOrNull(): T? = when (this) {
    is Result.Success -> value
    is Result.Failure -> null
}

inline fun <T, E, R> Result<T, E>.map(transform: (T) -> R): Result<R, E> = when (this) {
    is Result.Success -> Result.Success(transform(value))
    is Result.Failure -> this
}

inline fun <T, E, R> Result<T, E>.flatMap(transform: (T) -> Result<R, E>): Result<R, E> =
    when (this) {
        is Result.Success -> transform(value)
        is Result.Failure -> this
    }

inline fun <T, E, F> Result<T, E>.mapFailure(transform: (E) -> F): Result<T, F> = when (this) {
    is Result.Success -> this
    is Result.Failure -> Result.Failure(transform(error))
}

inline fun <T, E, R> Result<T, E>.fold(onSuccess: (T) -> R, onFailure: (E) -> R): R = when (this) {
    is Result.Success -> onSuccess(value)
    is Result.Failure -> onFailure(error)
}

inline fun <T, E> Result<T, E>.getOrElse(onFailure: (E) -> T): T = when (this) {
    is Result.Success -> value
    is Result.Failure -> onFailure(error)
}

inline fun <T, E> Result<T, E>.handleFailure(onFailure: (E) -> Unit) {
    if (this is Result.Failure) onFailure(error)
}

inline fun <T, E> captureResult(mapError: (Exception) -> E, block: () -> T): Result<T, E> = try {
    Result.Success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.Failure(mapError(error))
}

inline fun <T> captureResult(message: String, block: () -> T): Result<T, String> =
    captureResult({ message }, block)
