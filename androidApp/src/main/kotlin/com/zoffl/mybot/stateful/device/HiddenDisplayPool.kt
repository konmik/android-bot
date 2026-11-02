package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.gateway.device.DeviceError

data class HiddenDisplayPoolState(
    val owner: String? = null,
    val generation: Long = 0,
    val idleDeadline: Long = 0,
    val hasTarget: Boolean = false,
)

class HiddenDisplayPool<T> {
    fun interface Factory<T> {
        fun create(): Result<T, DeviceError>
    }

    private var target: T? = null
    private val mutableState = MutableStateFlow(HiddenDisplayPoolState())
    val state = mutableState.asStateFlow()

    fun withTarget(action: (T) -> Unit) { target?.let(action) }

    fun <R> useTarget(action: (T) -> R): R? = target?.let(action)

    fun acquire(nextOwner: String, factory: Factory<T>): Result<T, DeviceError> {
        val current = state.value
        if (current.owner != null && current.owner != nextOwner) return Result.Failure(DeviceError("busy", "busy"))
        val acquired = target ?: factory.create().getOrElse { return Result.Failure(it) }.also { target = it }
        mutableState.value = current.copy(owner = nextOwner, generation = current.generation + 1, idleDeadline = 0, hasTarget = true)
        return Result.Success(acquired)
    }

    fun owned(requestedOwner: String): T? = if (state.value.owner != null && state.value.owner == requestedOwner) target else null

    fun release(requestedOwner: String, now: Long): Boolean {
        if (owned(requestedOwner) == null) return false
        mutableState.value = state.value.copy(owner = null, generation = state.value.generation + 1, idleDeadline = now + 60_000)
        return true
    }

    fun expire(expectedGeneration: Long, now: Long): T? {
        val current = state.value
        if (current.owner != null || current.generation != expectedGeneration || current.idleDeadline == 0L || now < current.idleDeadline) return null
        return destroy()
    }

    fun destroy(): T? {
        val previous = target
        target = null
        mutableState.value = HiddenDisplayPoolState(generation = state.value.generation + 1)
        return previous
    }
}
