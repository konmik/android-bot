package com.zoffl.mybot.result

import kotlin.coroutines.cancellation.CancellationException

data class UserFacingError(
    val message: String,
    val exception: Exception? = null,
)

inline fun <T> operation(name: String, block: () -> T): Result<T, UserFacingError> {
    return try {
        Result.Success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(UserFacingError("Failed to $name", error))
    }
}
