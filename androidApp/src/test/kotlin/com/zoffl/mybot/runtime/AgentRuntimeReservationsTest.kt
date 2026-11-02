package com.zoffl.mybot.runtime

import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations

class AgentRuntimeReservationsTest {
    @Test
    fun conversationRemainsReservedUntilItsClosingWorkerHasStopped() = runTest {
        val reservations = AgentRuntimeReservations()
        val stopped = CompletableDeferred<Unit>()
        var closing = false
        assertTrue(reservations.reserve("conversation", { closing }, stopped))
        assertFalse(reservations.reserve("conversation", { false }, CompletableDeferred()))
        reservations.awaitAvailable("conversation").assertFailure()
        closing = true
        assertTrue(reservations.hasClosingSessions())
        val available = async(start = CoroutineStart.UNDISPATCHED) { reservations.awaitAvailable("conversation") }
        assertFalse(available.isCompleted)
        reservations.release("conversation", stopped)
        stopped.complete(Unit)
        available.await().assertSuccess()
        reservations.awaitAvailable("conversation").assertSuccess()
        assertFalse(reservations.hasClosingSessions())
        assertTrue(reservations.reserve("conversation", { false }, CompletableDeferred()))
    }

    @Test
    fun aPreviousWorkerCannotReleaseAReplacementWorkersReservation() = runTest {
        val reservations = AgentRuntimeReservations()
        val previous = CompletableDeferred<Unit>()
        val replacement = CompletableDeferred<Unit>()
        assertTrue(reservations.reserve("conversation", { true }, previous))
        reservations.release("conversation", previous)
        previous.complete(Unit)
        assertTrue(reservations.reserve("conversation", { false }, replacement))
        reservations.release("conversation", previous)
        reservations.awaitAvailable("conversation").assertFailure()
        assertFalse(reservations.reserve("conversation", { false }, CompletableDeferred()))
    }
}
