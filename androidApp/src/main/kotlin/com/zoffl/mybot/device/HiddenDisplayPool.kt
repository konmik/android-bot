package com.zoffl.mybot.device

internal class HiddenDisplayPool<T> {
    fun interface Factory<T> {
        fun create(): T
    }

    var target: T? = null
    var owner: String? = null
    var generation = 0L
    var idleDeadline = 0L

    fun acquire(nextOwner: String, factory: Factory<T>): T {
        if (owner != null && owner != nextOwner) throw IllegalStateException("busy")
        val acquired = target ?: factory.create().also { target = it }
        owner = nextOwner
        generation++
        idleDeadline = 0
        return acquired
    }

    fun owned(requestedOwner: String): T? = if (owner != null && owner == requestedOwner) target else null

    fun release(requestedOwner: String, now: Long): Boolean {
        if (owned(requestedOwner) == null) return false
        owner = null
        generation++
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
        idleDeadline = 0
        generation++
        return previous
    }
}
