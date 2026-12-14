package com.zoffl.mybot.runtime

import com.zoffl.mybot.stateful.chat.toChatItems
import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatTool
import com.zoffl.mybot.stateful.chat.ChatToolCallDetails
import com.zoffl.mybot.stateful.chat.ChatToolStatus
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatRow
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.PiActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.chat.text
import com.zoffl.mybot.stateful.chat.conversationSubmission

class ChatHistoryTest {
    @Test
    fun snapshotsKeepHistoryRequestsPendingAndRetainPageMetadata() {
        val snapshot = decodeSessionEvent("""{"type":"snapshot","data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"recent","role":"user","content":"Hello"}],"historyCursor":"recent","hasOlderMessages":true}}""").assertSuccess()
        val state = ChatState(loadingHistory = true).receive(snapshot)
        assertEquals("recent", state.messages.single().id)
        assertEquals("recent", state.historyCursor)
        assertEquals(1L, state.historyPageRevision)
        assertEquals(state.historyPageRevision, state.receive(snapshot).historyPageRevision)
        assertTrue(state.hasOlderMessages)
        assertTrue(state.loadingHistory)
        val restored = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[],"historyCursor":"older","hasOlderMessages":true}}""").assertSuccess())
        assertEquals("older", restored.historyCursor)
        assertTrue(restored.hasOlderMessages)
    }

    @Test
    fun historySnapshotReplacesTheWindowBeforeAcknowledgementCompletesTheRequest() {
        val published = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working, loadingHistory = true, historyError = "Retry").receive(
            decodeSessionEvent("""{"type":"snapshot","data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"old","role":"user","content":"Earlier"},{"id":"new","role":"assistant","content":"Streaming"}],"historyCursor":"old","hasOlderMessages":true}}""").assertSuccess(),
        )
        assertTrue(published.loadingHistory)
        val state = published.receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"load_history","success":true}""").assertSuccess())
        assertEquals(listOf("old", "new"), state.messages.map { it.id })
        assertEquals("old", state.historyCursor)
        assertEquals(1L, state.historyPageRevision)
        assertTrue(state.hasOlderMessages)
        assertEquals(false, state.loadingHistory)
        assertEquals(null, state.historyError)
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals(PiActivity.Idle, state.activity)
    }

    @Test
    fun historyFailureDoesNotReleaseAnActivePrompt() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working, loadingHistory = true,
            messages = listOf(ChatMessage(ChatRole.Assistant, "Still working")), historyCursor = "recent", hasOlderMessages = true)
        val failed = state.receive(decodeSessionEvent("""{"id":"test-response","type":"response","command":"load_history","success":false,"error":"Read failed"}""").assertSuccess())
        assertEquals(state.messages, failed.messages)
        assertEquals(state.historyCursor, failed.historyCursor)
        assertEquals(state.historyPageRevision, failed.historyPageRevision)
        assertEquals(state.hasOlderMessages, failed.hasOlderMessages)
        assertEquals(ChatPhase.Responding, failed.phase)
        assertEquals(PiActivity.Working, failed.activity)
        assertEquals(null, failed.error)
        assertEquals("Read failed", failed.historyError)
        assertEquals(false, failed.loadingHistory)
    }

    @Test
    fun prependingHistoryPreservesVisibleRowKeys() {
        val recent = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"recent","role":"assistant","content":[{"type":"text","text":"Before"},{"type":"toolCall","id":"call"},{"type":"text","text":"After"}]}]}}""").assertSuccess())
        val expanded = recent.receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"older","role":"user","content":"Earlier"},{"id":"recent","role":"assistant","content":[{"type":"text","text":"Before"},{"type":"toolCall","id":"call"},{"type":"text","text":"After"}]}]}}""").assertSuccess())
        assertEquals(recent.messages.toChatItems(), expanded.messages.toChatItems().drop(1))
        assertEquals(recent.messages.toChatItems().size, recent.messages.toChatItems().map { it.key }.toSet().size)
    }

    @Test
    fun nativeSnapshotsReplacePartialTextWithTheFinalMessage() {
        val partial = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Hi"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working..."}}""").assertSuccess())
        assertEquals("Hi", partial.messages.last().text)
        assertEquals(ChatPhase.Responding, partial.phase)
        val done = partial.receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Hi there"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertSuccess())
        assertEquals(listOf(ChatMessage(ChatRole.User, "Hello"), ChatMessage(ChatRole.Assistant, "Hi there")), done.messages)
        assertEquals(ChatPhase.Ready, done.phase)
    }

    @Test
    fun sessionHistoryIncludesUserAssistantAndToolText() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"Hi"}]},{"role":"toolResult","content":[{"type":"text","text":"Done"}]}]}}""").assertSuccess())
        assertEquals(listOf("Hello", "Hi", "Done"), state.messages.map { it.text })
        assertEquals(ChatRole.Tool, state.messages.last().role)
    }

    @Test
    fun rejectedPendingPromptsRestoreTheNativeComposerState() {
        val ready = ChatState(phase = ChatPhase.Ready)
        var turn = conversationSubmission("prompt-1", ready, ChatPrompt("Run task", emptyList()))
        val received = turn.observe(turn.showIn(ready), decodeSessionEvent("""{"id":"prompt-1","type":"response","command":"prompt","success":false,"error":"Bad prompt"}""").assertSuccess()).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Ready, received.phase)
        assertTrue(turn.complete)
    }

    @Test
    fun assistantErrorsAreVisibleInHistory() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[],"errorMessage":"Provider unavailable"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertSuccess())
        assertTrue(state.messages.last().text.contains("Provider unavailable"))
    }

    @Test
    fun historyGroupsToolsAndRetainsArgumentsOutputAndFailure() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"role":"user","content":"Check files"},
            {"role":"assistant","content":[{"type":"text","text":"Checking."},{"type":"toolCall","id":"a","name":"bash","arguments":{"command":"secret command"}},{"type":"toolCall","id":"b","name":"read","arguments":{}}]},
            {"role":"toolResult","toolCallId":"a","content":[{"type":"text","text":"secret result"}]},
            {"role":"toolResult","toolCallId":"b","isError":true,"content":[{"type":"text","text":"secret failure"}]},
            {"role":"assistant","content":[]},
            {"role":"assistant","content":[{"type":"text","text":"Finished."}]}
        ]}}""").assertSuccess())

        assertEquals(listOf(
            ChatRow.Message(ChatRole.User, "Check files"),
            ChatRow.Message(ChatRole.Assistant, "Checking."),
            ChatRow.Tools(listOf(
                ChatTool("a", "bash", "{\"command\":\"secret command\"}", "secret result", status = ChatToolStatus.Complete, details = ChatToolCallDetails.Command("secret command")),
                ChatTool("b", "read", "{}", "secret failure", status = ChatToolStatus.Failed),
            )),
            ChatRow.Message(ChatRole.Assistant, "Finished."),
        ), state.messages.toChatItems().map { it.row })
        assertEquals("secret result", state.messages[2].text)
        assertEquals("secret failure", state.messages[3].text)
    }

    @Test
    fun liveSnapshotsCountCallsBeforeResultsAndMatchRestoredHistory() {
        val calls = """{"role":"assistant","content":[{"type":"toolCall","id":"a","name":"bash","arguments":{}},{"type":"toolCall","id":"b","name":"read","arguments":{}}]}"""
        val results = """{"role":"toolResult","toolCallId":"a","content":"hidden"},{"role":"toolResult","toolCallId":"b","isError":true,"content":"failed"}"""
        val live = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[$calls],"historyCursor":null,"hasOlderMessages":false,"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working..."}}""").assertSuccess())
        assertEquals(2, (live.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.size)
        val complete = live.receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[$calls,$results],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertSuccess())
        assertEquals(listOf(ChatToolStatus.Complete, ChatToolStatus.Failed), (complete.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.map { it.status })
        val restored = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[$calls,$results],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertSuccess())
        assertEquals(restored.messages.toChatItems().map { it.row }, complete.messages.toChatItems().map { it.row })
        assertEquals(3, complete.messages.size)
    }

    @Test
    fun textSeparatesToolGroupsAndPreservesOrderWithinMessages() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"role":"assistant","content":[{"type":"toolCall","id":"a"},{"type":"text","text":"Between calls."},{"type":"toolCall","id":"b"}]},
            {"role":"toolResult","toolCallId":"a","content":"hidden"},
            {"role":"toolResult","toolCallId":"b","content":"hidden"},
            {"role":"user","content":"Continue"},
            {"role":"assistant","content":[{"type":"toolCall","id":"c"}]}
        ]}}""").assertSuccess())
        assertEquals(listOf(
            ChatRow.Tools(listOf(ChatTool("a", "", "", "hidden", status = ChatToolStatus.Complete))),
            ChatRow.Message(ChatRole.Assistant, "Between calls."),
            ChatRow.Tools(listOf(ChatTool("b", "", "", "hidden", status = ChatToolStatus.Complete))),
            ChatRow.Message(ChatRole.User, "Continue"),
            ChatRow.Tools(listOf(ChatTool("c", "", ""))),
        ), state.messages.toChatItems().map { it.row })
    }

    @Test
    fun resultOnlyHistoryCountsDistinctCallsIncludingFailures() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"role":"toolResult","toolCallId":"a","content":"hidden"},
            {"role":"toolResult","toolCallId":"a","content":"replayed"},
            {"role":"toolResult","toolCallId":"b","isError":true,"content":"failed"}
        ]}}""").assertSuccess())
        assertEquals(2, (state.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.size)
        val tools = (state.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools
        assertEquals(listOf("replayed", "failed"), tools.map { it.output })
        assertEquals(listOf(ChatToolStatus.Complete, ChatToolStatus.Failed), tools.map { it.status })
    }

    @Test
    fun screenshotResultsMatchTheirCallsAcrossOtherMessages() {
        val state = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"id":"result","role":"toolResult","toolCallId":"phone-call","toolName":"phone","content":[{"type":"text","text":"Captured"},{"type":"image","path":"/screenshots/phone.png","mimeType":"image/png"}]},
            {"id":"user","role":"user","content":"Continue"},
            {"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"phone","arguments":{"actions":[{"command":"tap","x":12,"y":34}]}}]},
            {"id":"answer","role":"assistant","content":"Done"}
        ]}}""").assertSuccess())

        assertEquals(3, state.messages.toChatItems().map { it.row }.size)
        assertEquals(ChatRow.Message(ChatRole.User, "Continue"), state.messages.toChatItems().map { it.row }.first())
        val tool = (state.messages.toChatItems().map { it.row }[1] as ChatRow.Tools).tools.single()
        assertEquals("phone", tool.name)
        assertEquals("{\"actions\":[{\"command\":\"tap\",\"x\":12,\"y\":34}]}", tool.arguments)
        assertEquals("Captured", tool.output)
        assertEquals(listOf(ChatImage("/screenshots/phone.png", "image/png")), tool.images)
        assertEquals(ChatToolStatus.Complete, tool.status)
        assertEquals("message:call:tool:0", state.messages.toChatItems()[1].key)
    }

    @Test
    fun partialAndFinalToolSnapshotsKeepTheirRowKey() {
        val live = ChatState().receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[{"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"phone","arguments":{}}]}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working..."}}""").assertSuccess())
        val done = live.receive(decodeSessionEvent("""{"type":"snapshot","data":{"messages":[{"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"phone","arguments":{"screenshot":true}}]}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertSuccess())
        assertEquals(live.messages.toChatItems().single().key, done.messages.toChatItems().single().key)
        assertEquals(
            ChatTool("phone-call", "phone", "{\"screenshot\":true}", details = ChatToolCallDetails.Phone(emptyList(), includesScreenshot = true)),
            (done.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.single(),
        )
    }
}
