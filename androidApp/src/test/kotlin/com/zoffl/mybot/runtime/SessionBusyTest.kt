package com.zoffl.mybot.runtime

import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.DecodedWireEvent
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.gateway.runtime.PiSessionEvent
import com.zoffl.mybot.gateway.runtime.chatMessageText
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.chatPhaseOf
import com.zoffl.mybot.stateful.chat.conversationSubmission
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.chat.showIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.stateful.chat.data

class SessionBusyTest {
    private fun event(json: String): PiSessionEvent = when (val decoded = decodeSessionEvent(json).assertSuccess()) {
        is DecodedWireEvent.Snapshot -> PiSessionEvent.Snapshot(decoded.snapshot, decoded.error)
        is DecodedWireEvent.Response -> PiSessionEvent.PromptReply(decoded.success, decoded.error)
        is DecodedWireEvent.Fatal -> PiSessionEvent.Fatal(decoded.error)
        DecodedWireEvent.Ignored -> error("Ignored event")
    }

    @Test
    fun backgroundTasksKeepTheConversationBusyAfterStreamingEnds() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":false,"isBusy":true,"messages":[{"role":"assistant","content":"Waiting for worker"}]}}"""))
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertTrue(state.data.agentBusy)
        assertEquals(PiActivity.Working, state.data.activity)
        assertEquals("Waiting for worker", chatMessageText(state.data.messages.single()))
        val finished = state.receive(event("""{"type":"snapshot","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isBusy":false}}"""))
        assertEquals(ChatPhase.Ready, chatPhaseOf(finished))
        assertFalse(finished.data.agentBusy)
        assertEquals(PiActivity.Idle, finished.data.activity)
    }

    @Test
    fun acceptedPromptWaitsForBackgroundTasksToFinish() {
        val initial = ChatState.Ready()
        var turn = conversationSubmission("prompt-1", initial, ChatPrompt("Run worker", emptyList()))
        var state = turn.observe(turn.showIn(initial), event("""{"type":"response","id":"prompt-1","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isBusy":true,"messages":[{"id":"user-1","role":"user","content":"Run worker"}]}}""")).also { turn = it.submission }.chat
        assertFalse(turn.complete)
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isBusy":false,"messages":[{"id":"user-1","role":"user","content":"Run worker"},{"role":"assistant","content":"Worker finished"}]}}""")).also { turn = it.submission }.chat
        assertTrue(turn.complete)
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
        assertEquals("Worker finished", chatMessageText(state.data.messages.last()))
    }
}
