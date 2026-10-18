package com.zoffl.mybot.pi

import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryTest {
    @Test
    fun streamingTextWithoutMessageIsShownAndFinalMessageReplacesIt() {
        var state = ChatState(phase = ChatPhase.Responding)
        state = state.receive(JSONObject("""{"type":"message_start","message":{"role":"user","content":"Hello"}}"""))
        state = state.receive(JSONObject("""{"type":"message_end","message":{"role":"user","content":"Hello"}}"""))
        state = state.receive(JSONObject("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        state = state.receive(JSONObject("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"Hi"}}"""))
        assertEquals("Hi", state.messages.last().text)
        state = state.receive(JSONObject("""{"type":"message_end","message":{"role":"assistant","content":[{"type":"text","text":"Hi there"}]}}"""))
        assertEquals(listOf(ChatMessage(ChatRole.User, "Hello"), ChatMessage(ChatRole.Assistant, "Hi there")), state.messages)
        assertEquals(ChatPhase.Responding, state.phase)
        state = state.receive(JSONObject("""{"type":"agent_settled"}"""))
        assertEquals(ChatPhase.Ready, state.phase)
    }

    @Test
    fun sessionHistoryIncludesUserAssistantAndToolText() {
        val state = ChatState().receive(JSONObject("""{"type":"response","command":"get_messages","success":true,"data":{"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"Hi"}]},{"role":"toolResult","content":[{"type":"text","text":"Done"}]}]}}"""))
        assertEquals(listOf("Hello", "Hi", "Done"), state.messages.map { it.text })
        assertEquals(ChatRole.Tool, state.messages.last().role)
    }

    @Test
    fun rejectedAndHandledPromptsReleaseTheComposer() {
        val responding = ChatState(phase = ChatPhase.Responding)
        val rejected = responding.receive(JSONObject("""{"type":"response","command":"prompt","success":false,"error":"Bad prompt"}"""))
        assertEquals(ChatPhase.Ready, rejected.phase)
        assertEquals("Bad prompt", rejected.error)
        val handled = responding.receive(JSONObject("""{"type":"response","command":"prompt","success":true,"data":{"disposition":"handled"}}"""))
        assertEquals(ChatPhase.Ready, handled.phase)
    }

    @Test
    fun assistantErrorsAreVisibleInHistory() {
        val state = ChatState().receive(JSONObject("""{"type":"message_start","message":{"role":"assistant","content":[],"errorMessage":"Provider unavailable"}}"""))
        assertTrue(state.messages.last().text.contains("Provider unavailable"))
    }
}
