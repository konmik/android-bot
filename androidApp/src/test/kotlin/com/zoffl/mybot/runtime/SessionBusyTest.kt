package com.zoffl.mybot.runtime

import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.PiActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.chat.text
import com.zoffl.mybot.stateful.chat.conversationSubmission

class SessionBusyTest {
    private fun event(json: String) = decodeSessionEvent(json).assertSuccess()

    @Test
    fun backgroundTasksKeepTheConversationBusyAfterStreamingEnds() {
        val state = ChatState().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":false,"isBusy":true,"messages":[{"role":"assistant","content":"Waiting for worker"}]}}"""))
        assertEquals(ChatPhase.Responding, state.phase)
        assertTrue(state.agentBusy)
        assertEquals(PiActivity.Working, state.activity)
        assertEquals("Waiting for worker", state.messages.single().text)
        val finished = state.receive(event("""{"type":"snapshot","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isBusy":false}}"""))
        assertEquals(ChatPhase.Ready, finished.phase)
        assertFalse(finished.agentBusy)
        assertEquals(PiActivity.Idle, finished.activity)
    }

    @Test
    fun acceptedPromptWaitsForBackgroundTasksToFinish() {
        val initial = ChatState(phase = ChatPhase.Ready)
        var turn = conversationSubmission("prompt-1", initial, ChatPrompt("Run worker", emptyList()))
        var state = turn.observe(turn.showIn(initial), event("""{"type":"response","id":"prompt-1","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isBusy":true,"messages":[{"id":"user-1","role":"user","content":"Run worker"}]}}""")).also { turn = it.submission }.chat
        assertFalse(turn.complete)
        assertEquals(ChatPhase.Responding, state.phase)
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isBusy":false,"messages":[{"id":"user-1","role":"user","content":"Run worker"},{"role":"assistant","content":"Worker finished"}]}}""")).also { turn = it.submission }.chat
        assertTrue(turn.complete)
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals("Worker finished", state.messages.last().text)
    }
}
