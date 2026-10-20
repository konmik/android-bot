package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatRow
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.CompactionReason
import com.zoffl.mybot.chat.PiActivity
import com.zoffl.mybot.chat.ThinkingLevel
import com.zoffl.mybot.serialization.appJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCompatibilityTest {
    @Test
    fun savedConversationsAcceptPlainTextAndStructuredAnswersWithoutShowingPrivateReasoning() {
        val state = ChatState().receive(event("""{"type":"snapshot","data":{"messages":[
            {"role":"system","content":"Private system instructions"},
            {"role":"user","content":"What changed?"},
            {"role":"assistant","content":[{"type":"thinking","thinking":"Private reasoning"},{"type":"text","text":"The tests improved."}]}
        ]}}"""))

        assertEquals(listOf(ChatRow.Message(ChatRole.User, "What changed?"),
            ChatRow.Message(ChatRole.Assistant, "The tests improved.")), state.rows)
        assertEquals(ChatPhase.Ready, state.phase)
    }

    @Test
    fun unrecognizedAgentEventsDoNotEraseTheConversationOrReleaseAnActivePrompt() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working,
            messages = listOf(ChatMessage(ChatRole.User, "Keep working")))

        val updated = state.receive(event("""{"type":"future_agent_event","extra":"new protocol information"}"""))

        assertEquals(listOf(ChatRow.Message(ChatRole.User, "Keep working")), updated.rows)
        assertEquals(ChatPhase.Responding, updated.phase)
        assertEquals(PiActivity.Working, updated.activity)
    }

    @Test
    fun startupRejectionShowsAnErrorWithoutDiscardingSavedMessages() {
        val state = ChatState(messages = listOf(ChatMessage(ChatRole.User, "Saved question")))

        val failed = state.receive(event("""{"type":"response","command":"get_messages","success":false,"error":"Session unavailable"}"""))

        assertEquals(ChatPhase.Failed, failed.phase)
        assertEquals("Session unavailable", failed.error)
        assertEquals(listOf(ChatRow.Message(ChatRole.User, "Saved question")), failed.rows)
    }

    @Test
    fun historyFailureCanBeRetriedWithoutReleasingTheCurrentAnswer() {
        val initial = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working, loadingHistory = true,
            messages = listOf(ChatMessage(ChatRole.Assistant, "Current answer")), historyCursor = "recent", hasOlderMessages = true)

        val failed = initial.receive(event("""{"type":"response","command":"load_history","success":false}"""))

        assertFalse(failed.loadingHistory)
        assertEquals("Could not load older messages.", failed.historyError)
        assertEquals(listOf(ChatRow.Message(ChatRole.Assistant, "Current answer")), failed.rows)
        assertEquals("recent", failed.historyCursor)
        assertTrue(failed.hasOlderMessages)
        assertEquals(ChatPhase.Responding, failed.phase)

        val retried = failed.copy(loadingHistory = true).receive(event("""{"type":"response","command":"load_history","success":true,"data":{"messages":[
            {"role":"user","content":"Earlier question"},{"role":"assistant","content":"Current answer"}
        ],"historyCursor":"earlier","hasOlderMessages":false}}"""))

        assertEquals(listOf("Earlier question", "Current answer"), retried.messages.map { it.text })
        assertEquals("earlier", retried.historyCursor)
        assertFalse(retried.hasOlderMessages)
        assertFalse(retried.loadingHistory)
        assertEquals(null, retried.historyError)
        assertEquals(ChatPhase.Responding, retried.phase)
        assertEquals(PiActivity.Working, retried.activity)
    }

    @Test
    fun reconnectingDuringSummarizationRestoresItsStatusAndConversation() {
        val state = ChatState().receive(event("""{"type":"snapshot","reason":"manual","data":{"activity":"compacting","isBusy":true,
            "messages":[{"role":"user","content":"Summarize this conversation"}]}}"""))

        assertEquals(PiActivity.Compacting(CompactionReason.Manual), state.activity)
        assertEquals(ChatPhase.Responding, state.phase)
        assertTrue(state.agentBusy)
        assertEquals(listOf(ChatRow.Message(ChatRole.User, "Summarize this conversation")), state.rows)
    }

    @Test
    fun reconnectingDuringRetryRestoresProgressAndKeepsTheComposerBusy() {
        val state = ChatState().receive(event("""{"type":"snapshot","attempt":2,"maxAttempts":4,"delayMs":2500,
            "data":{"activity":"retrying","isBusy":true,"messages":[{"role":"user","content":"Try again"}]}}"""))

        val retry = state.activity as PiActivity.Retrying
        assertEquals(2, retry.attempt)
        assertEquals(4, retry.maxAttempts)
        assertEquals(2500L, retry.delayMs)
        assertEquals(ChatPhase.Responding, state.phase)
        assertTrue(state.agentBusy)
        assertEquals("Try again", state.messages.single().text)
    }

    @Test
    fun refreshingAgentSettingsDoesNotDiscardChatHistory() {
        val state = ChatState(phase = ChatPhase.Ready, messages = listOf(ChatMessage(ChatRole.Assistant, "Saved answer")))

        val refreshed = state.receive(event("""{"type":"response","command":"get_state","success":true,"data":{"thinkingLevel":"max","isBusy":true}}"""))

        assertEquals(ThinkingLevel.Max, refreshed.thinkingLevel)
        assertTrue(refreshed.agentBusy)
        assertEquals(listOf(ChatRow.Message(ChatRole.Assistant, "Saved answer")), refreshed.rows)
    }

    private fun event(json: String) = appJson.decodeFromString<SessionEvent>(json)
}
