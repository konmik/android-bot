package com.zoffl.mybot.chat

import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ConversationAction
import com.zoffl.mybot.stateful.chat.ConversationProtocolEvent
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationProtocol
import com.zoffl.mybot.stateful.chat.ConversationStage
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConversationProtocolVerificationTest {
    private val idle = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
    private val initialized = ConversationProtocolEvent.Native(SessionEvent(id = "startup", type = "response", command = "get_messages", success = true, data = idle))
    private val busy = ConversationProtocolEvent.Native(SessionEvent(type = "snapshot", data = idle.copy(isBusy = true, isStreaming = true, activity = "working")))
    private val finished = ConversationProtocolEvent.Native(SessionEvent(type = "snapshot", data = idle))

    @Test fun successfulStateResponseAloneDoesNotAdmitPrompts() {
        val state = ConversationProtocol().reduce(ConversationProtocolEvent.Native(SessionEvent(id = "state", type = "response",
            command = "get_state", success = true, data = idle))).protocol
        val send = state.reduce(ConversationProtocolEvent.Send("prompt", ChatPrompt("Wait for history", emptyList()), ConversationOrigin.OpenChat))
        assertFalse(send.accepted)
        assertEquals(ChatPhase.Starting, send.protocol.published().phase)
        assertTrue(send.actions.isEmpty())
    }

    @Test fun controlCompletionRequiresItsReplyAndMatchingCleanup() {
        val active = ConversationProtocol().reduce(initialized).protocol.reduce(busy).protocol
        val stopping = active.reduce(ConversationProtocolEvent.Control("stop", ChatControl.Stop)).protocol
        val wrong = stopping.reduce(reply("old-stop"))
        assertEquals(stopping, wrong.protocol)
        assertTrue(wrong.actions.isEmpty())
        val received = stopping.reduce(reply("stop"))
        val cleanup = received.actions.filterIsInstance<ConversationAction.FinishDevice>().single()
        assertEquals(ChatPhase.Responding, received.protocol.published().phase)
        assertTrue(received.actions.none { it is ConversationAction.CompleteControl })
        val stale = received.protocol.reduce(ConversationProtocolEvent.CleanupFinished(cleanup.id + 1))
        assertEquals(received.protocol, stale.protocol)
        assertTrue(stale.actions.isEmpty())
        val completed = received.protocol.reduce(ConversationProtocolEvent.CleanupFinished(cleanup.id))
        assertEquals(ChatPhase.Ready, completed.protocol.published().phase)
        assertEquals(listOf(ConversationAction.CompleteControl("stop", true)), completed.actions)
        val duplicate = completed.protocol.reduce(ConversationProtocolEvent.CleanupFinished(cleanup.id))
        assertEquals(completed.protocol, duplicate.protocol)
        assertTrue(duplicate.actions.isEmpty())
    }

    @Test fun obsoleteControlTimeoutCannotFailAReplacementRequest() {
        val active = ConversationProtocol().reduce(initialized).protocol.reduce(busy).protocol
        val first = active.reduce(ConversationProtocolEvent.Control("first", ChatControl.Stop)).protocol
        val rejected = first.reduce(ConversationProtocolEvent.Native(SessionEvent(id = "first", type = "response", command = "abort", error = "Rejected"))).protocol
        val second = rejected.reduce(ConversationProtocolEvent.Control("second", ChatControl.Stop))
        assertTrue(second.accepted)
        val obsolete = second.protocol.reduce(ConversationProtocolEvent.ControlTimedOut("first"))
        assertEquals(second.protocol, obsolete.protocol)
        assertTrue(obsolete.actions.isEmpty())
    }

    @Test fun boundedEventOrdersPreserveTerminalStateAndControlOwnership() {
        data class Explored(val protocol: ConversationProtocol, val attempted: Set<String>, val cleanups: Int, val completed: Set<String>)
        data class Pending(val explored: Explored, val trace: List<ConversationProtocolEvent>)
        val queue = ArrayDeque<Pending>()
        val initial = Explored(ConversationProtocol(), emptySet(), 0, emptySet())
        val visited = mutableSetOf(initial)
        queue.add(Pending(initial, emptyList()))
        var sawCleanup = false
        var sawTwoControls = false
        var transitions = 0
        while (queue.isNotEmpty()) {
            val (current, trace) = queue.removeFirst()
            val protocol = current.protocol
            val events = buildList {
                add(ConversationProtocolEvent.Close)
                add(ConversationProtocolEvent.Fail("Transport failed"))
                add(ConversationProtocolEvent.AccessChanged(true))
                add(ConversationProtocolEvent.CleanupFinished(1))
                add(ConversationProtocolEvent.CleanupFinished(2))
                add(ConversationProtocolEvent.CleanupFinished(99))
                for (id in listOf("first", "second")) {
                    add(ConversationProtocolEvent.ControlTimedOut(id))
                    if (id !in current.attempted) add(ConversationProtocolEvent.Control(id, ChatControl.Stop))
                }
                if (protocol.stage !is ConversationStage.Releasing) {
                    add(initialized)
                    add(busy)
                    add(finished)
                    add(reply("first"))
                    add(reply("second"))
                    add(reply("obsolete"))
                }
            }
            for (event in events) {
                val result = protocol.reduce(event)
                val cleanups = current.cleanups + result.actions.count { it is ConversationAction.FinishDevice }
                if (cleanups > 2) continue
                transitions++
                val path = (trace + event).joinToString("\n")
                assertEquals(result, protocol.reduce(event), path)
                if (protocol.terminal && event != ConversationProtocolEvent.Close) {
                    assertEquals(protocol, result.protocol, path)
                    assertTrue(result.actions.isEmpty(), path)
                }
                if (protocol.terminal || protocol.stage is ConversationStage.Releasing) {
                    assertFalse(result.accepted && event is ConversationProtocolEvent.Control, path)
                    assertTrue(result.actions.none { it is ConversationAction.Enqueue }, path)
                }
                val completions = result.actions.filterIsInstance<ConversationAction.CompleteControl>()
                assertTrue(completions.none { it.id in current.completed }, path)
                val attempted = current.attempted + listOfNotNull((event as? ConversationProtocolEvent.Control)?.id)
                val next = Explored(result.protocol, attempted, cleanups, current.completed + completions.map { it.id })
                sawCleanup = sawCleanup || cleanups > 0
                sawTwoControls = sawTwoControls || attempted.size == 2
                if (visited.add(next)) queue.add(Pending(next, trace + event))
            }
        }
        assertTrue(sawCleanup)
        assertTrue(sawTwoControls)
        assertTrue(transitions > visited.size)
        println("Verified ${visited.size} states and $transitions transitions with two control identities and two cleanup operations.")
    }

    private fun reply(id: String) = ConversationProtocolEvent.Native(SessionEvent(id = id, type = "response", command = "abort", success = true, data = idle))
}
