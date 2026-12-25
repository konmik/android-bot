package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.gateway.runtime.encodeSessionCommand
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.conversationSubmission
import com.zoffl.android.bot.stateful.chat.observe
import com.zoffl.android.bot.stateful.chat.showIn
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

class PromptTest {
    private fun event(json: String): PiSessionEvent = when (val decoded = decodeSessionEvent(json).assertSuccess()) {
        is DecodedWireEvent.Snapshot -> PiSessionEvent.Snapshot(decoded.snapshot, decoded.error)
        is DecodedWireEvent.Response -> when (decoded.command) {
            "prompt" -> PiSessionEvent.PromptReply(decoded.success, decoded.error)
            "load_history" -> PiSessionEvent.HistoryReply(decoded.success, decoded.error)
            else -> error("Unexpected command ${decoded.command}")
        }
        is DecodedWireEvent.Fatal -> PiSessionEvent.Fatal(decoded.error)
        DecodedWireEvent.Ignored -> error("Ignored event")
    }

    @Test
    fun promptsPreserveNewlinesAndQuotes() {
        val text = "Say \"hello\"\nthen continue"
        val command = encodeSessionCommand("chat-1", "prompt", message = text).toJsonObject()
        assertEquals("chat-1", command.getValue("id").jsonPrimitive.content)
        assertEquals("prompt", command.getValue("type").jsonPrimitive.content)
        assertEquals(text, command.getValue("message").jsonPrimitive.content)
    }

    @Test
    fun promptWaitsForItsAcceptedTurnInsteadOfLateStartupSnapshots() {
        var state: ChatState = ChatState.Ready(ChatConversationData(messages = listOf(ChatMessage(ChatRole.User, listOf(ChatContent.Text("Earlier")), id = "old"))))
        var turn = conversationSubmission("prompt-1", state, ChatPrompt("Run", emptyList()))
        state = turn.showIn(state)
        fun receive(json: String) { state = turn.observe(state, event(json)).also { turn = it.submission }.chat }
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"old","role":"user","content":"Earlier"}]}}""")
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertEquals(PiActivity.Idle, state.data.activity)
        assertFalse(turn.complete)
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[]}}""")
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        receive("""{"id":"another-prompt","type":"response","command":"load_history","success":true}""")
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","messages":[{"id":"new","role":"user","content":"Run"}],"isStreaming":true}}""")
        assertFalse(turn.complete)
        receive("""{"id":"prompt-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"old","role":"user","content":"Earlier"}]}}""")
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertFalse(turn.complete)
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"new","role":"user","content":"Run"},{"id":"answer","role":"assistant","content":"Done"}]}}""")
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
        assertEquals("Done", chatMessageText(state.data.messages.last()))
        assertTrue(turn.complete)
    }

    @Test
    fun aFastTurnStillWaitsForItsOwnAcceptance() {
        val initial = ChatState.Ready()
        var turn = conversationSubmission("prompt-1", initial, ChatPrompt("Run", emptyList()))
        var state = turn.showIn(initial)
        val finished = event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"new","role":"user","content":"Run"},{"id":"answer","role":"assistant","content":"Done"}]}}""")
        state = turn.observe(state, finished).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertFalse(turn.complete)
        state = turn.observe(state, event("""{"id":"prompt-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        state = turn.observe(state, finished).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
        assertTrue(turn.complete)
    }
}
