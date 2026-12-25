package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.ThinkingLevel
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.receive
import com.zoffl.android.bot.util.UiText
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

class PiActivityTest {
    private fun ChatState.event(json: String): ChatState = when (val decoded = decodeSessionEvent(json).assertSuccess()) {
        is DecodedWireEvent.Snapshot -> receive(PiSessionEvent.Snapshot(decoded.snapshot, decoded.error))
        is DecodedWireEvent.Response -> when (decoded.command) {
            "prompt" -> receive(PiSessionEvent.PromptReply(decoded.success, decoded.error))
            "steer" -> receive(PiSessionEvent.SteerReply(decoded.success, decoded.error))
            else -> this
        }
        is DecodedWireEvent.Fatal -> receive(PiSessionEvent.Fatal(decoded.error))
        DecodedWireEvent.Ignored -> this
    }

    @Test
    fun durableSnapshotsKeepBusySessionsBusyAndReplacePartialReplies() {
        val busy = ChatState.NotStarted().event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"activity":"working","activityMessage":"Working...","isStreaming":true,"thinkingLevel":"low","messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":[{"type":"text","text":"Partial"}]}]}}""")
        assertEquals(ChatPhase.Responding, chatPhaseOf(busy))
        assertEquals(PiActivity.Working, busy.data.activity)
        assertEquals(ThinkingLevel.Low, busy.data.thinkingLevel)
        assertEquals(listOf("Hello", "Partial"), busy.data.messages.map(::chatMessageText))
        val done = busy.event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Complete"}]}}""")
        assertEquals(ChatPhase.Ready, chatPhaseOf(done))
        assertEquals(PiActivity.Idle, done.data.activity)
        assertEquals(listOf("Hello", "Complete"), done.data.messages.map(::chatMessageText))
    }

    @Test
    fun durableSnapshotErrorsAreVisibleWithoutLosingHistory() {
        val state = ChatState.NotStarted().event("""{"type":"snapshot","error":"Provider unavailable","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"role":"user","content":"Hello"}]}}""")
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
        assertEquals(UiText.Literal("Provider unavailable"), state.data.error)
        assertEquals("Hello", chatMessageText(state.data.messages.single()))
        assertEquals(null, state.event("""{"type":"snapshot","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":true}}""").data.error)
    }

    @Test
    fun requestResultsDoNotReplaceNativeActivity() {
        val state = ChatState.Responding(ChatConversationData(activity = PiActivity.Working))
        for (json in listOf(
            """{"id":"test-response","type":"response","command":"prompt","success":false,"error":"Rejected"}""",
            """{"id":"test-response","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""",
        )) {
            val received = state.event(json)
            assertEquals(PiActivity.Working, received.data.activity)
            assertEquals(ChatPhase.Responding, chatPhaseOf(received))
        }
    }

    @Test
    fun nativeActivityIsNotInferredFromBusyFlags() {
        val busy = ChatState.NotStarted().event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"activity":"idle","activityMessage":"","isStreaming":false,"thinkingLevel":"off","messages":[]}}""")
        assertEquals(PiActivity.Idle, busy.data.activity)
        assertEquals("", busy.data.activityMessage)
        assertEquals(ChatPhase.Responding, chatPhaseOf(busy))
        assertEquals(true, busy.data.agentBusy)
        val working = busy.event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"activity":"working","activityMessage":"Working...","isStreaming":false,"thinkingLevel":"off","messages":[]}}""")
        assertEquals(PiActivity.Working, working.data.activity)
        assertEquals(ChatPhase.Ready, chatPhaseOf(working))
    }

    @Test
    fun rejectedModelSelectionPreservesThePublishedBusySnapshot() {
        val busy = ChatState.NotStarted().event("""{"type":"snapshot","data":{"model":{"provider":"deepseek","modelId":"deepseek-v4-pro"},"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"activity":"working","activityMessage":"Working...","isStreaming":true,"thinkingLevel":"high","messages":[{"role":"assistant","content":"Still working"}]}}""")
        val rejected = busy.event("""{"id":"model-1","type":"response","command":"steer","success":false,"error":"Unknown model"}""")
        assertEquals(chatPhaseOf(busy), chatPhaseOf(rejected))
        assertEquals(busy.data.activity, rejected.data.activity)
        assertEquals(busy.data.activityMessage, rejected.data.activityMessage)
        assertEquals(busy.data.agentBusy, rejected.data.agentBusy)
        assertEquals(busy.data.model, rejected.data.model)
        assertEquals(busy.data.messages, rejected.data.messages)
        assertEquals(UiText.Literal("Unknown model"), rejected.data.error)
    }

    @Test
    fun thinkingLevelComesFromPiAndDoesNotInventAnActivity() {
        val state = ChatState.NotStarted().event("""{"type":"snapshot","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"activity":"idle","activityMessage":"","thinkingLevel":"xhigh"}}""")
        assertEquals(ThinkingLevel.Xhigh, state.data.thinkingLevel)
        assertEquals(PiActivity.Idle, state.data.activity)
    }

    @Test
    fun snapshotsReplaceNativeStatusWithoutInventingLabels() {
        val state = ChatState.Ready().event("""{"type":"snapshot","attempt":3,"delayMs":1200,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,"activity":"retrying","activityMessage":"Retrying (attempt 3): source error","thinkingLevel":"max"}}""")
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertEquals(true, state.data.agentBusy)
        assertEquals(ThinkingLevel.Max, state.data.thinkingLevel)
        assertEquals(3, (state.data.activity as PiActivity.Retrying).attempt)
        assertEquals("Retrying (attempt 3): source error", state.data.activityMessage)
    }

    @Test
    fun unknownEventsCannotInventConversationState() {
        val state = ChatState.Responding(ChatConversationData(activity = PiActivity.Working,
            activityMessage = "Waiting for deferred response...", thinkingLevel = ThinkingLevel.High))
        for (type in listOf("future", "turn_start", "agent_end", "agent_settled", "compaction_start", "message_update")) {
            assertEquals(DecodedWireEvent.Ignored, decodeSessionEvent("""{"type":"$type"}""").assertSuccess())
            assertEquals(state, state.event("""{"type":"$type"}"""))
        }
    }
}
