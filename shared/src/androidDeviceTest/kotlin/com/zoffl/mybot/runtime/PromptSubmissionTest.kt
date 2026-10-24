package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.PiActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSubmissionTest {
    private val prompt = ChatPrompt("Explain this photo", listOf(ChatImage("/attachments/photo.png", "image/png")))
    private val history = listOf(ChatMessage(ChatRole.User, "Earlier question"), ChatMessage(ChatRole.Assistant, "Earlier answer"))

    @Test
    fun rejectedPromptsRestoreTextAndAttachmentsWithoutLosingTheConversation() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        val turn = PromptTurn("send-1", initial, prompt)

        val rejected = turn.receive(initial.copy(phase = ChatPhase.Responding), event(
            """{"id":"send-1","type":"response","command":"prompt","success":false,"error":"Provider unavailable"}""",
        ))

        assertEquals(prompt, rejected.rejectedPrompt)
        assertEquals(history, rejected.messages)
        assertEquals("Provider unavailable", rejected.error)
        assertEquals(ChatPhase.Ready, rejected.phase)
        assertEquals(PiActivity.Idle, rejected.activity)
        assertTrue(turn.complete)
    }

    @Test
    fun locallyHandledCommandsReleaseTheComposerWithoutWaitingForAnAssistantReply() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        val turn = PromptTurn("send-1", initial, ChatPrompt("/help", emptyList()))

        val handled = turn.receive(initial.copy(phase = ChatPhase.Responding), event(
            """{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"handled"}}""",
        ))

        assertEquals(ChatPhase.Ready, handled.phase)
        assertEquals(history, handled.messages)
        assertNull(handled.rejectedPrompt)
        assertNull(turn.unacceptedPrompt)
        assertTrue(turn.complete)
    }

    @Test
    fun streamingAcceptanceDoesNotReleaseTheComposerBeforeTheAnswerFinishes() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        val turn = PromptTurn("send-1", initial, prompt)
        var state = initial.copy(phase = ChatPhase.Responding)
        state = turn.receive(state, event("""{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}"""))
        state = turn.receive(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","isStreaming":true,"messages":[{"id":"new-question","role":"user","content":"Explain this photo"},{"id":"answer","role":"assistant","content":"It shows"}]}}"""))

        assertFalse(turn.complete)
        assertEquals(ChatPhase.Responding, state.phase)
        assertEquals("It shows", state.messages.last().text)
        assertNull(turn.unacceptedPrompt)

        state = turn.receive(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[{"id":"new-question","role":"user","content":"Explain this photo"},{"id":"answer","role":"assistant","content":"It shows a mountain."}]}}"""))

        assertTrue(turn.complete)
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals("It shows a mountain.", state.messages.last().text)
        assertNull(state.rejectedPrompt)
    }

    @Test
    fun acknowledgementsForOtherRequestsDoNotLoseTheUnsentPrompt() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        val turn = PromptTurn("send-1", initial, prompt)

        val state = turn.receive(initial.copy(phase = ChatPhase.Responding), event(
            """{"id":"another-request","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""",
        ))

        assertFalse(turn.complete)
        assertEquals(prompt, turn.unacceptedPrompt)
        assertEquals(ChatPhase.Responding, state.phase)
        assertEquals(history, state.messages)
    }

    private fun event(json: String) = decodeSessionEvent(json)
}
