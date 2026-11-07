package com.zoffl.mybot.chat

import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ConversationAction
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationState
import com.zoffl.mybot.stateful.chat.ConversationStage
import com.zoffl.mybot.stateful.chat.ConversationTransition
import com.zoffl.mybot.util.Transform
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConversationStateVerificationTest {
    private val idle = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
    private val initialized = SessionEvent(id = "startup", type = "response", command = "get_messages", success = true, data = idle)
    private val busy = SessionEvent(type = "snapshot", data = idle.copy(isBusy = true, isStreaming = true, activity = "working"))
    private val finished = SessionEvent(type = "snapshot", data = idle)

    @Test fun successfulStateResponseAloneDoesNotAdmitPrompts() {
        val state = ConversationState().receive(SessionEvent(id = "state", type = "response",
            command = "get_state", success = true, data = idle)).state
        val send = state.send("prompt", ChatPrompt("Wait for history", emptyList()), ConversationOrigin.OpenChat)
        assertFalse(send.accepted)
        assertEquals(ChatPhase.Starting, send.state.chat.phase)
        assertTrue(send.actions.isEmpty())
    }

    @Test fun controlCompletionRequiresItsReplyAndMatchingCleanup() {
        val active = ConversationState().receive(initialized).state.receive(busy).state
        val stopping = active.requestControl("stop", ChatControl.Stop).state
        val wrong = stopping.receive(reply("old-stop"))
        assertEquals(stopping, wrong.state)
        assertTrue(wrong.actions.isEmpty())
        val received = stopping.receive(reply("stop"))
        val cleanup = received.actions.filterIsInstance<ConversationAction.FinishDevice>().single()
        assertEquals(ChatPhase.Responding, received.state.chat.phase)
        assertTrue(received.actions.none { it is ConversationAction.CompleteControl })
        val stale = received.state.cleanupFinished(cleanup.id + 1)
        assertEquals(received.state, stale.state)
        assertTrue(stale.actions.isEmpty())
        val completed = received.state.cleanupFinished(cleanup.id)
        assertEquals(ChatPhase.Ready, completed.state.chat.phase)
        assertEquals(listOf(ConversationAction.CompleteControl("stop", true)), completed.actions)
        val duplicate = completed.state.cleanupFinished(cleanup.id)
        assertEquals(completed.state, duplicate.state)
        assertTrue(duplicate.actions.isEmpty())
    }

    @Test fun obsoleteControlTimeoutCannotFailAReplacementRequest() {
        val active = ConversationState().receive(initialized).state.receive(busy).state
        val first = active.requestControl("first", ChatControl.Stop).state
        val rejected = first.receive(SessionEvent(id = "first", type = "response", command = "abort", error = "Rejected")).state
        val second = rejected.requestControl("second", ChatControl.Stop)
        assertTrue(second.accepted)
        val obsolete = second.state.controlTimedOut("first")
        assertEquals(second.state, obsolete.state)
        assertTrue(obsolete.actions.isEmpty())
    }

    @Test fun boundedEventOrdersPreserveTerminalStateAndControlOwnership() {
        data class Explored(val state: ConversationState, val attempted: Set<String>, val cleanups: Int, val completed: Set<String>, val releases: Int = 0)
        data class Pending(val explored: Explored, val trace: List<Step>)
        val queue = ArrayDeque<Pending>()
        val initial = Explored(ConversationState(), emptySet(), 0, emptySet())
        val visited = mutableSetOf(initial)
        queue.add(Pending(initial, emptyList()))
        var sawCleanup = false
        var sawTwoControls = false
        var transitions = 0
        while (queue.isNotEmpty()) {
            val (current, trace) = queue.removeFirst()
            val state = current.state
            val steps = buildList {
                add(Step("close", { this.state.close() }, closes = true))
                add(Step("fail", { this.state.fail("Transport failed") }))
                add(Step("access required", { this.state.accessChanged(true) }))
                if (state.nextCommandId < 3) add(Step("reserve command ID", { ConversationTransition(this.state.advanceCommandId()) }, advancesCommand = true))
                if (state.diagnosticTail.isEmpty()) add(Step("diagnostic line", { ConversationTransition(this.state.appendDiagnostic("diagnostic")) }, appendsDiagnostic = true))
                for (id in listOf(1L, 2L, 99L)) add(Step("cleanup $id", { this.state.cleanupFinished(id) }))
                for (id in listOf("first", "second")) {
                    add(Step("timeout $id", { this.state.controlTimedOut(id) }))
                    if (id !in current.attempted) add(Step("stop $id", { this.state.requestControl(id, ChatControl.Stop) }, controlId = id))
                }
                if (state.stage !is ConversationStage.Releasing) {
                    add(native(initialized))
                    add(native(busy))
                    add(native(finished))
                    add(native(reply("first")))
                    add(native(reply("second")))
                    add(native(reply("obsolete")))
                }
            }
            for (step in steps) {
                val result = step.applyTo(state)
                val cleanups = current.cleanups + result.actions.count { it is ConversationAction.FinishDevice }
                if (cleanups > 2) continue
                transitions++
                val path = (trace + step).joinToString("\n")
                assertEquals(result, step.applyTo(state), path)
                if (!step.advancesCommand) assertEquals(state.nextCommandId, result.state.nextCommandId, path)
                if (!step.appendsDiagnostic) assertEquals(state.diagnosticTail, result.state.diagnosticTail, path)
                if (state.terminal && !step.closes) {
                    assertEquals(state, result.state, path)
                    assertTrue(result.actions.isEmpty(), path)
                }
                if (state.terminal || state.stage is ConversationStage.Releasing) {
                    assertFalse(result.accepted && step.controlId != null, path)
                    assertTrue(result.actions.none { it is ConversationAction.Enqueue }, path)
                }
                val completions = result.actions.filterIsInstance<ConversationAction.CompleteControl>()
                assertTrue(completions.none { it.id in current.completed }, path)
                val releases = current.releases + result.actions.count { it == ConversationAction.ReleaseDevice }
                assertTrue(releases <= 1, path)
                val attempted = current.attempted + listOfNotNull(step.controlId)
                val next = Explored(result.state, attempted, cleanups, current.completed + completions.map { it.id }, releases)
                sawCleanup = sawCleanup || cleanups > 0
                sawTwoControls = sawTwoControls || attempted.size == 2
                if (visited.add(next)) queue.add(Pending(next, trace + step))
            }
        }
        assertTrue(sawCleanup)
        assertTrue(sawTwoControls)
        assertTrue(transitions > visited.size)
        println("Verified ${visited.size} states and $transitions transitions with two control identities, two cleanup operations, two command reservations and one diagnostic line.")
    }

    private data class Step(
        val name: String,
        val transform: Transform<ConversationTransition>,
        val controlId: String? = null,
        val closes: Boolean = false,
        val advancesCommand: Boolean = false,
        val appendsDiagnostic: Boolean = false,
    ) {
        fun applyTo(state: ConversationState) = transform(ConversationTransition(state))
        override fun toString() = name
    }

    private fun native(event: SessionEvent) = Step("native $event", { this.state.receive(event) })

    private fun reply(id: String) = SessionEvent(id = id, type = "response", command = "abort", success = true, data = idle)
}
