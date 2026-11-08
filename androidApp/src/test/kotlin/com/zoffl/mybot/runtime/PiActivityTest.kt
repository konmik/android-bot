package com.zoffl.mybot.runtime

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.receive

class PiActivityTest {
    private fun ChatState.event(json: String) = receive(decodeSessionEvent(json).assertSuccess())

    @Test
    fun durableSnapshotsKeepBusySessionsBusyAndReplacePartialReplies() {
        val busy = ChatState().event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"activity":"working","activityMessage":"Working... (esc to abort)","isStreaming":true,"thinkingLevel":"low","messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":[{"type":"text","text":"Partial"}]}]}}""")
        assertEquals(ChatPhase.Responding, busy.phase)
        assertEquals(PiActivity.Working, busy.activity)
        assertEquals(ThinkingLevel.Low, busy.thinkingLevel)
        assertEquals(listOf("Hello", "Partial"), busy.messages.map { it.text })
        val done = busy.event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Complete"}]}}""")
        assertEquals(ChatPhase.Ready, done.phase)
        assertEquals(PiActivity.Idle, done.activity)
        assertEquals(listOf("Hello", "Complete"), done.messages.map { it.text })
    }

    @Test
    fun durableSnapshotErrorsAreVisibleWithoutLosingHistory() {
        val state = ChatState().event("""{"type":"snapshot","error":"Provider unavailable","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"role":"user","content":"Hello"}]}}""")
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals("Provider unavailable", state.error)
        assertEquals("Hello", state.messages.single().text)
        assertEquals(null, state.event("""{"type":"snapshot","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working... (esc to abort)","isStreaming":true}}""").error)
    }

    @Test
    fun requestResultsDoNotReplaceNativeActivity() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working)
        for (json in listOf(
            """{"id":"test-response","type":"response","command":"prompt","success":false,"error":"Rejected"}""",
            """{"id":"test-response","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""",
        )) {
            val received = state.event(json)
            assertEquals(PiActivity.Working, received.activity)
            assertEquals(ChatPhase.Responding, received.phase)
        }
    }

    @Test
    fun nativeActivityIsNotInferredFromBusyFlags() {
        val busy = ChatState().event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"activity":"idle","activityMessage":"","isStreaming":false,"thinkingLevel":"off","messages":[]}}""")
        assertEquals(PiActivity.Idle, busy.activity)
        assertEquals("", busy.activityMessage)
        assertEquals(ChatPhase.Responding, busy.phase)
        assertEquals(true, busy.agentBusy)
        val working = busy.event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"activity":"working","activityMessage":"Working... (esc to abort)","isStreaming":false,"thinkingLevel":"off","messages":[]}}""")
        assertEquals(PiActivity.Working, working.activity)
        assertEquals(ChatPhase.Ready, working.phase)
    }

    @Test
    fun rejectedModelSelectionPreservesThePublishedBusySnapshot() {
        val busy = ChatState().event("""{"type":"snapshot","data":{"model":{"provider":"deepseek","modelId":"deepseek-v4-pro"},"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"activity":"working","activityMessage":"Working... (esc to abort)","isStreaming":true,"thinkingLevel":"high","messages":[{"role":"assistant","content":"Still working"}]}}""")
        val rejected = busy.event("""{"id":"model-1","type":"response","command":"set_model","success":false,"error":"Unknown model"}""")
        assertEquals(busy.phase, rejected.phase)
        assertEquals(busy.activity, rejected.activity)
        assertEquals(busy.activityMessage, rejected.activityMessage)
        assertEquals(busy.agentBusy, rejected.agentBusy)
        assertEquals(busy.model, rejected.model)
        assertEquals(busy.messages, rejected.messages)
        assertEquals("Unknown model", rejected.error)
    }

    @Test
    fun thinkingLevelComesFromPiAndDoesNotInventAnActivity() {
        val state = ChatState().event("""{"id":"test-response","type":"response","command":"get_state","success":true,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"activity":"idle","activityMessage":"","thinkingLevel":"xhigh"}}""")
        assertEquals(ThinkingLevel.Xhigh, state.thinkingLevel)
        assertEquals(PiActivity.Idle, state.activity)
    }

    @Test
    fun fullStateResponsesReplaceNativeStatusWithoutInventingLabels() {
        for (command in listOf("get_state", "get_messages", "load_history")) {
            val state = ChatState(phase = ChatPhase.Ready).event("""{"id":"state-1","type":"response","command":"$command","success":true,"attempt":3,"delayMs":1200,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,"activity":"retrying","activityMessage":"Retrying (attempt 3): source error","thinkingLevel":"max"}}""")
            assertEquals(ChatPhase.Responding, state.phase)
            assertEquals(true, state.agentBusy)
            assertEquals(ThinkingLevel.Max, state.thinkingLevel)
            assertEquals(3, (state.activity as PiActivity.Retrying).attempt)
            assertEquals("Retrying (attempt 3): source error", state.activityMessage)
        }
    }

    @Test
    fun unknownEventsCannotInventConversationState() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working,
            activityMessage = "Waiting for deferred response...", thinkingLevel = ThinkingLevel.High)
        for (type in listOf("future", "turn_start", "agent_end", "agent_settled", "compaction_start", "message_update")) {
            assertEquals(state, state.event("""{"type":"$type"}"""))
        }
    }
}
