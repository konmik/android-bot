package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse

class HiddenDisplayPool<T> {
    private var target: T? = null
    private var owner: String? = null
    private var generation: Long = 0
    private var idleDeadline: Long = 0

    fun target(): T? = target

    fun owner(): String? = owner

    fun generation(): Long = generation

    fun idleDeadline(): Long = idleDeadline

    fun acquire(nextOwner: String, factory: () -> Result<T, DeviceError>): Result<T, DeviceError> {
        if (owner != null && owner != nextOwner) return Result.Failure(DeviceError("busy", "busy"))
        val acquired = target ?: factory().getOrElse { return Result.Failure(it) }.also { target = it }
        owner = nextOwner
        generation += 1
        idleDeadline = 0
        return Result.Success(acquired)
    }

    fun owned(requestedOwner: String): T? = if (owner != null && owner == requestedOwner) target else null

    fun release(requestedOwner: String, now: Long): Boolean {
        if (owned(requestedOwner) == null) return false
        owner = null
        generation += 1
        idleDeadline = now + 60_000
        return true
    }

    fun expire(expectedGeneration: Long, now: Long): T? {
        if (owner != null || generation != expectedGeneration || idleDeadline == 0L || now < idleDeadline) return null
        return destroy()
    }

    fun destroy(): T? {
        val previous = target
        target = null
        owner = null
        generation += 1
        idleDeadline = 0
        return previous
    }
}
