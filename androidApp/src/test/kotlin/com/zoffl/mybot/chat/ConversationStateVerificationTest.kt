package com.zoffl.mybot.chat

import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ConversationState
import com.zoffl.mybot.stateful.chat.ConversationStage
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
            command = "get_state", success = true, data = idle))
        val send = state.send("prompt", ChatPrompt("Wait for history", emptyList()))
        assertEquals(state, send)
        assertEquals(ChatPhase.Starting, send.chat.phase)
    }

    @Test fun controlCompletionRequiresItsReplyAndMatchingCleanup() {
        val active = ConversationState().receive(initialized).receive(busy)
        val stopping = active.requestControl("stop", ChatControl.Stop)
        val wrong = stopping.receive(reply("old-stop"))
        assertEquals(stopping, wrong)
        val received = stopping.receive(reply("stop"))
        val cleanup = received.stage as ConversationStage.Releasing
        assertEquals(ChatPhase.Responding, received.chat.phase)
        val stale = received.cleanupFinished(cleanup.id + 1)
        assertEquals(received, stale)
        val completed = received.cleanupFinished(cleanup.id)
        assertEquals(ChatPhase.Ready, completed.chat.phase)
        assertEquals("stop", cleanup.completion?.id)
        assertEquals(true, cleanup.completion?.success)
        val duplicate = completed.cleanupFinished(cleanup.id)
        assertEquals(completed, duplicate)
    }

    @Test fun obsoleteControlTimeoutCannotFailAReplacementRequest() {
        val active = ConversationState().receive(initialized).receive(busy)
        val first = active.requestControl("first", ChatControl.Stop)
        val rejected = first.receive(SessionEvent(id = "first", type = "response", command = "abort", error = "Rejected"))
        val second = rejected.requestControl("second", ChatControl.Stop)
        assertEquals("second", second.control?.id)
        val obsolete = second.controlTimedOut("first")
        assertEquals(second, obsolete)
    }

    @Test fun boundedEventOrdersPreserveTerminalStateAndControlOwnership() {
        data class Explored(val state: ConversationState, val attempted: Set<String>, val cleanups: Int, val completed: Set<String>)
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
                add(Step("close", { close() }, closes = true))
                add(Step("fail", { fail("Transport failed") }))
                add(Step("access required", { accessChanged(true) }))
                if (state.nextCommandId < 3) add(Step("reserve command ID", { advanceCommandId() }, advancesCommand = true))
                if (state.diagnosticTail.isEmpty()) add(Step("diagnostic line", { appendDiagnostic("diagnostic") }, appendsDiagnostic = true))
                for (id in listOf(1L, 2L, 99L)) add(Step("cleanup $id", { cleanupFinished(id) }))
                for (id in listOf("first", "second")) {
                    add(Step("timeout $id", { controlTimedOut(id) }))
                    if (id !in current.attempted) add(Step("stop $id", { requestControl(id, ChatControl.Stop) }, controlId = id))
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
                val cleanups = current.cleanups + (result.nextCleanupId - state.nextCleanupId).toInt()
                if (cleanups > 2) continue
                transitions++
                val path = (trace + step).joinToString("\n")
                assertEquals(result, step.applyTo(state), path)
                if (!step.advancesCommand) assertEquals(state.nextCommandId, result.nextCommandId, path)
                if (!step.appendsDiagnostic) assertEquals(state.diagnosticTail, result.diagnosticTail, path)
                if (state.terminal && !step.closes) {
                    assertEquals(state, result, path)
                }
                if (state.terminal || state.stage is ConversationStage.Releasing) {
                    if (step.controlId != null) assertEquals(state, result, path)
                }
                val completion = when {
                    state.stage is ConversationStage.Releasing && result.stage !is ConversationStage.Releasing -> state.stage.completion?.id
                    state.control != null && result.control == null && result.stage !is ConversationStage.Releasing -> state.control.id
                    else -> null
                }
                assertFalse(completion != null && completion in current.completed, path)
                val attempted = current.attempted + listOfNotNull(step.controlId)
                val next = Explored(result, attempted, cleanups, current.completed + listOfNotNull(completion))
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
        val transform: Transform<ConversationState>,
        val controlId: String? = null,
        val closes: Boolean = false,
        val advancesCommand: Boolean = false,
        val appendsDiagnostic: Boolean = false,
    ) {
        fun applyTo(state: ConversationState) = transform(state)
        override fun toString() = name
    }

    private fun native(event: SessionEvent) = Step("native $event", { receive(event) })

    private fun reply(id: String) = SessionEvent(id = id, type = "response", command = "abort", success = true, data = idle)
}
