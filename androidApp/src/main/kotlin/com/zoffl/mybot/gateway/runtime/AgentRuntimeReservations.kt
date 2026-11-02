package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.result.Result
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

class AgentRuntimeReservations {
    private class Reservation(val isClosing: () -> Boolean, val closed: CompletableDeferred<Unit>)
    private val entries = ConcurrentHashMap<String, Reservation>()

    fun reserve(sessionId: String, isClosing: () -> Boolean, closed: CompletableDeferred<Unit>): Boolean =
        entries.putIfAbsent(sessionId, Reservation(isClosing, closed)) == null

    fun release(sessionId: String, closed: CompletableDeferred<Unit>) {
        entries.computeIfPresent(sessionId) { _, reservation -> if (reservation.closed === closed) null else reservation }
    }

    fun hasClosingSessions(): Boolean = entries.values.any { it.isClosing() }

    suspend fun awaitAvailable(sessionId: String): Result<Unit, String> {
        val reservation = entries[sessionId] ?: return Result.Success(Unit)
        if (!reservation.isClosing()) return Result.Failure("This conversation is already running.")
        reservation.closed.await()
        return Result.Success(Unit)
    }
}
