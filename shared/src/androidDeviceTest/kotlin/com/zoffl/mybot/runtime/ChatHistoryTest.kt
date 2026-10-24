package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatTool
import com.zoffl.mybot.chat.ChatToolStatus
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatRow
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.PiActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryTest {
    @Test
    fun snapshotsKeepHistoryRequestsPendingAndRetainPageMetadata() {
        val state = ChatState(loadingHistory = true).receive(decodeSessionEvent("""{"type":"snapshot","data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[{"id":"recent","role":"user","content":"Hello"}],"historyCursor":"recent","hasOlderMessages":true}}"""))
        assertEquals("recent", state.messages.single().id)
        assertEquals("recent", state.historyCursor)
        assertTrue(state.hasOlderMessages)
        assertTrue(state.loadingHistory)
        val restored = ChatState().receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"get_messages","success":true,"data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[],"historyCursor":"older","hasOlderMessages":true}}"""))
        assertEquals("older", restored.historyCursor)
        assertTrue(restored.hasOlderMessages)
    }

    @Test
    fun loadedHistoryReplacesTheWindowAndPreservesStreaming() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working, loadingHistory = true, historyError = "Retry").receive(
            decodeSessionEvent("""{"id":"test-response","type":"response","command":"load_history","success":true,"data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[{"id":"old","role":"user","content":"Earlier"},{"id":"new","role":"assistant","content":"Streaming"}],"historyCursor":"old","hasOlderMessages":true}}"""),
        )
        assertEquals(listOf("old", "new"), state.messages.map { it.id })
        assertEquals("old", state.historyCursor)
        assertTrue(state.hasOlderMessages)
        assertEquals(false, state.loadingHistory)
        assertEquals(null, state.historyError)
        assertEquals(ChatPhase.Responding, state.phase)
        assertEquals(PiActivity.Working, state.activity)
    }

    @Test
    fun historyFailureDoesNotReleaseAnActivePrompt() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working, loadingHistory = true,
            messages = listOf(ChatMessage(ChatRole.Assistant, "Still working")), historyCursor = "recent", hasOlderMessages = true)
        val failed = state.receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"load_history","success":false,"error":"Read failed"}"""))
        assertEquals(state.messages, failed.messages)
        assertEquals(state.historyCursor, failed.historyCursor)
        assertEquals(state.hasOlderMessages, failed.hasOlderMessages)
        assertEquals(ChatPhase.Responding, failed.phase)
        assertEquals(PiActivity.Working, failed.activity)
        assertEquals(null, failed.error)
        assertEquals("Read failed", failed.historyError)
        assertEquals(false, failed.loadingHistory)
    }

    @Test
    fun prependingHistoryPreservesVisibleRowKeys() {
        val recent = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[{"id":"recent","role":"assistant","content":[{"type":"text","text":"Before"},{"type":"toolCall","id":"call"},{"type":"text","text":"After"}]}]}}"""))
        val expanded = recent.receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"load_history","success":true,"data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[{"id":"older","role":"user","content":"Earlier"},{"id":"recent","role":"assistant","content":[{"type":"text","text":"Before"},{"type":"toolCall","id":"call"},{"type":"text","text":"After"}]}]}}"""))
        assertEquals(recent.items, expanded.items.drop(1))
        assertEquals(recent.items.size, recent.items.map { it.key }.toSet().size)
    }

    @Test
    fun streamingTextWithoutMessageIsShownAndFinalMessageReplacesIt() {
        var state = ChatState(phase = ChatPhase.Responding)
        state = state.receive(decodeSessionEvent("""{"type":"message_start","message":{"role":"user","content":"Hello"}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_end","message":{"role":"user","content":"Hello"}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"Hi"}}"""))
        assertEquals("Hi", state.messages.last().text)
        state = state.receive(decodeSessionEvent("""{"type":"message_end","message":{"role":"assistant","content":[{"type":"text","text":"Hi there"}]}}"""))
        assertEquals(listOf(ChatMessage(ChatRole.User, "Hello"), ChatMessage(ChatRole.Assistant, "Hi there")), state.messages)
        assertEquals(ChatPhase.Responding, state.phase)
        state = state.receive(decodeSessionEvent("""{"type":"agent_settled"}"""))
        assertEquals(ChatPhase.Ready, state.phase)
    }

    @Test
    fun sessionHistoryIncludesUserAssistantAndToolText() {
        val state = ChatState().receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"get_messages","success":true,"data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"Hi"}]},{"role":"toolResult","content":[{"type":"text","text":"Done"}]}]}}"""))
        assertEquals(listOf("Hello", "Hi", "Done"), state.messages.map { it.text })
        assertEquals(ChatRole.Tool, state.messages.last().role)
    }

    @Test
    fun rejectedAndHandledPromptsReleaseTheComposer() {
        val responding = ChatState(phase = ChatPhase.Responding)
        val rejected = responding.receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"prompt","success":false,"error":"Bad prompt"}"""))
        assertEquals(ChatPhase.Ready, rejected.phase)
        assertEquals("Bad prompt", rejected.error)
        val handled = responding.receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"prompt","success":true,"data":{"disposition":"handled"}}"""))
        assertEquals(ChatPhase.Ready, handled.phase)
    }

    @Test
    fun assistantErrorsAreVisibleInHistory() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"message_start","message":{"role":"assistant","content":[],"errorMessage":"Provider unavailable"}}"""))
        assertTrue(state.messages.last().text.contains("Provider unavailable"))
    }

    @Test
    fun historyGroupsToolsAndRetainsArgumentsOutputAndFailure() {
        val state = ChatState().receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"get_messages","success":true,"data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[
            {"role":"user","content":"Check files"},
            {"role":"assistant","content":[{"type":"text","text":"Checking."},{"type":"toolCall","id":"a","name":"bash","arguments":{"command":"secret command"}},{"type":"toolCall","id":"b","name":"read","arguments":{}}]},
            {"role":"toolResult","toolCallId":"a","content":[{"type":"text","text":"secret result"}]},
            {"role":"toolResult","toolCallId":"b","isError":true,"content":[{"type":"text","text":"secret failure"}]},
            {"role":"assistant","content":[]},
            {"role":"assistant","content":[{"type":"text","text":"Finished."}]}
        ]}}"""))

        assertEquals(listOf(
            ChatRow.Message(ChatRole.User, "Check files"),
            ChatRow.Message(ChatRole.Assistant, "Checking."),
            ChatRow.Tools(listOf(
                ChatTool("a", "bash", "{\"command\":\"secret command\"}", "secret result", status = ChatToolStatus.Complete),
                ChatTool("b", "read", "{}", "secret failure", status = ChatToolStatus.Failed),
            )),
            ChatRow.Message(ChatRole.Assistant, "Finished."),
        ), state.rows)
        assertEquals("secret result", state.messages[2].text)
        assertEquals("secret failure", state.messages[3].text)
    }

    @Test
    fun streamingCountsCallsBeforeResultsAndMatchesRestoredHistory() {
        val both = """{"role":"assistant","content":[{"type":"toolCall","id":"a","name":"bash","arguments":{}},{"type":"toolCall","id":"b","name":"read","arguments":{}}]}"""
        val resultA = """{"role":"toolResult","toolCallId":"a","content":[{"type":"text","text":"hidden"}]}"""
        val resultB = """{"role":"toolResult","toolCallId":"b","isError":true,"content":[{"type":"text","text":"failed"}]}"""
        var state = ChatState().receive(decodeSessionEvent("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        assertTrue(state.rows.isEmpty())
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_start","contentIndex":0,"id":"a","toolName":"bash"}}"""))
        assertEquals(1, (state.rows.single() as ChatRow.Tools).count)
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_start","contentIndex":1,"id":"b","toolName":"read"}}"""))
        assertEquals(2, (state.rows.single() as ChatRow.Tools).count)
        state = state.receive(decodeSessionEvent("""{"type":"message_end","message":$both}"""))
        for (result in listOf(resultA, resultB)) {
            state = state.receive(decodeSessionEvent("""{"type":"message_start","message":$result}"""))
            state = state.receive(decodeSessionEvent("""{"type":"message_end","message":$result}"""))
            assertEquals(2, (state.rows.single() as ChatRow.Tools).count)
        }
        val restored = ChatState().receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"get_messages","success":true,"data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[$both,$resultA,$resultB]}}"""))
        assertEquals(restored.rows, state.rows)
        assertEquals(3, state.messages.size)
    }

    @Test
    fun textSeparatesToolGroupsAndPreservesOrderWithinMessages() {
        val state = ChatState().receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"get_messages","success":true,"data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[
            {"role":"assistant","content":[{"type":"toolCall","id":"a"},{"type":"text","text":"Between calls."},{"type":"toolCall","id":"b"}]},
            {"role":"toolResult","toolCallId":"a","content":"hidden"},
            {"role":"toolResult","toolCallId":"b","content":"hidden"},
            {"role":"user","content":"Continue"},
            {"role":"assistant","content":[{"type":"toolCall","id":"c"}]}
        ]}}"""))
        assertEquals(listOf(
            ChatRow.Tools(listOf(ChatTool("a", "", "", "hidden", status = ChatToolStatus.Complete))),
            ChatRow.Message(ChatRole.Assistant, "Between calls."),
            ChatRow.Tools(listOf(ChatTool("b", "", "", "hidden", status = ChatToolStatus.Complete))),
            ChatRow.Message(ChatRole.User, "Continue"),
            ChatRow.Tools(listOf(ChatTool("c", "", ""))),
        ), state.rows)
    }

    @Test
    fun resultOnlyHistoryCountsDistinctCallsIncludingFailures() {
        val state = ChatState().receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"get_messages","success":true,"data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[
            {"role":"toolResult","toolCallId":"a","content":"hidden"},
            {"role":"toolResult","toolCallId":"a","content":"replayed"},
            {"role":"toolResult","toolCallId":"b","isError":true,"content":"failed"}
        ]}}"""))
        assertEquals(2, (state.rows.single() as ChatRow.Tools).count)
        val tools = (state.rows.single() as ChatRow.Tools).tools
        assertEquals(listOf("replayed", "failed"), tools.map { it.output })
        assertEquals(listOf(ChatToolStatus.Complete, ChatToolStatus.Failed), tools.map { it.status })
    }

    @Test
    fun screenshotResultsMatchTheirCallsAcrossOtherMessages() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[
            {"id":"result","role":"toolResult","toolCallId":"phone-call","toolName":"phone","content":[{"type":"text","text":"Captured"},{"type":"image","path":"/screenshots/phone.png","mimeType":"image/png"}]},
            {"id":"user","role":"user","content":"Continue"},
            {"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"phone","arguments":{"actions":[{"command":"tap","x":12,"y":34}]}}]},
            {"id":"answer","role":"assistant","content":"Done"}
        ]}}"""))

        assertEquals(3, state.rows.size)
        assertEquals(ChatRow.Message(ChatRole.User, "Continue"), state.rows.first())
        val tool = (state.rows[1] as ChatRow.Tools).tools.single()
        assertEquals("phone", tool.name)
        assertEquals("{\"actions\":[{\"command\":\"tap\",\"x\":12,\"y\":34}]}", tool.arguments)
        assertEquals("Captured", tool.output)
        assertEquals(listOf(ChatImage("/screenshots/phone.png", "image/png")), tool.images)
        assertEquals(ChatToolStatus.Complete, tool.status)
        assertEquals("message:call:tool:0", state.items[1].key)
    }

    @Test
    fun streamingToolArgumentsBecomeTheSameToolAsTheFinalSnapshot() {
        var state = ChatState().receive(decodeSessionEvent("""{"type":"message_start","message":{"id":"call","role":"assistant","content":[]}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_start","id":"phone-call","toolName":"phone","contentIndex":0}}"""))
        val key = state.items.single().key
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_delta","delta":"{\"screenshot\":","contentIndex":0}}"""))
        assertEquals("{\"screenshot\":", (state.messages.single().content.single() as ChatContent.ToolCall).arguments)
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_end","contentIndex":0,"toolCall":{"type":"toolCall","id":"phone-call","name":"phone","arguments":{"screenshot":true}}}}"""))
        val streamed = (state.rows.single() as ChatRow.Tools).tools.single()
        assertEquals(ChatTool("phone-call", "phone", "{\"screenshot\":true}"), streamed)
        val restored = state.receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","messages":[{"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"phone","arguments":{"screenshot":true}}]}]}}"""))
        assertEquals(state.items, restored.items)
        assertEquals(key, restored.items.single().key)
    }

    @Test
    fun indexedToolDeltasKeepArgumentsOnTheMatchingCall() {
        var state = ChatState().receive(decodeSessionEvent("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_start","id":"first","toolName":"read","contentIndex":0}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_start","id":"second","toolName":"bash","contentIndex":1}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_delta","delta":"{\"path\":","contentIndex":0}}"""))
        val tools = (state.rows.single() as ChatRow.Tools).tools
        assertEquals("{\"path\":", tools[0].arguments)
        assertEquals("", tools[1].arguments)
        assertEquals(listOf("read", "bash"), tools.map { it.name })
    }

    @Test
    fun streamingTextStaysOnEitherSideOfToolCalls() {
        var state = ChatState().receive(decodeSessionEvent("""{"type":"message_start","message":{"role":"assistant","content":[]}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"Before."}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_start","id":"a","toolName":"bash","contentIndex":1}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"toolcall_delta","delta":"hidden arguments","contentIndex":1}}"""))
        state = state.receive(decodeSessionEvent("""{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"After."}}"""))
        assertEquals(listOf(
            ChatRow.Message(ChatRole.Assistant, "Before."),
            ChatRow.Tools(listOf(ChatTool("a", "bash", "hidden arguments"))),
            ChatRow.Message(ChatRole.Assistant, "After."),
        ), state.rows)
    }
}
