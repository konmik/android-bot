package com.zoffl.mybot.runtime

import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.promptCommand
import com.zoffl.mybot.gateway.runtime.receive
import com.zoffl.mybot.stateful.chat.PromptTurn

class PromptTest {
    @Test
    fun promptsPreserveNewlinesAndQuotes() {
        val text = "Say \"hello\"\nthen continue"
        val command = appJson.parseToJsonElement(appJson.encodeToString(promptCommand("chat-1", text))).jsonObject
        assertEquals("chat-1", command.getValue("id").jsonPrimitive.content)
        assertEquals("prompt", command.getValue("type").jsonPrimitive.content)
        assertEquals(text, command.getValue("message").jsonPrimitive.content)
    }

    @Test
    fun promptWaitsForItsAcceptedTurnInsteadOfLateStartupSnapshots() {
        var state = ChatState(phase = ChatPhase.Ready, messages = listOf(ChatMessage(ChatRole.User, listOf(ChatContent.Text("Earlier")), id = "old")))
        var turn = PromptTurn("prompt-1", state, ChatPrompt("Run", emptyList()))
        state = turn.start(state)
        fun receive(json: String) { state = turn.receive(state, decodeSessionEvent(json).assertSuccess()).also { turn = it.turn }.chat }
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"old","role":"user","content":"Earlier"}]}}""")
        assertEquals(ChatPhase.Responding, state.phase)
        assertEquals(PiActivity.Idle, state.activity)
        assertFalse(turn.state.complete)
        receive("""{"id":"test-response","type":"response","command":"get_messages","success":true,"data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[]}}""")
        assertEquals(ChatPhase.Responding, state.phase)
        receive("""{"id":"another-prompt","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working... (esc to abort)","messages":[{"id":"new","role":"user","content":"Run"}],"isStreaming":true}}""")
        assertFalse(turn.state.complete)
        receive("""{"id":"prompt-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"old","role":"user","content":"Earlier"}]}}""")
        assertEquals(ChatPhase.Responding, state.phase)
        assertFalse(turn.state.complete)
        receive("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"new","role":"user","content":"Run"},{"id":"answer","role":"assistant","content":"Done"}]}}""")
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals("Done", state.messages.last().text)
        assertTrue(turn.state.complete)
    }

    @Test
    fun aFastTurnStillWaitsForItsOwnAcceptance() {
        val initial = ChatState(phase = ChatPhase.Ready)
        var turn = PromptTurn("prompt-1", initial, ChatPrompt("Run", emptyList()))
        var state = turn.start(initial)
        val finished = decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"new","role":"user","content":"Run"},{"id":"answer","role":"assistant","content":"Done"}]}}""").assertSuccess()
        state = turn.receive(state, finished).also { turn = it.turn }.chat
        assertEquals(ChatPhase.Responding, state.phase)
        assertFalse(turn.state.complete)
        state = turn.receive(state, decodeSessionEvent("""{"id":"prompt-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""").assertSuccess()).also { turn = it.turn }.chat
        assertEquals(ChatPhase.Responding, state.phase)
        state = turn.receive(state, finished).also { turn = it.turn }.chat
        assertEquals(ChatPhase.Ready, state.phase)
        assertTrue(turn.state.complete)
    }
}
