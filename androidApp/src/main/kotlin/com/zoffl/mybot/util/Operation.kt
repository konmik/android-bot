package com.zoffl.mybot.util

data class UserFacingError(
    val message: String,
    val exception: Exception? = null,
)

inline fun <T> operation(name: String, block: () -> T): Result<T, UserFacingError> =
    captureResult({ UserFacingError("Failed to $name", it) }, block)
