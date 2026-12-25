package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.ChatToolCallDetails
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatRow
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ChatTool
import com.zoffl.android.bot.stateful.chat.ChatToolStatus
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.conversationSubmission
import com.zoffl.android.bot.stateful.chat.observe
import com.zoffl.android.bot.stateful.chat.receive
import com.zoffl.android.bot.stateful.chat.showIn
import com.zoffl.android.bot.stateful.chat.toChatItems
import com.zoffl.android.bot.util.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

class ChatHistoryTest {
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
    fun snapshotsKeepHistoryRequestsPendingAndRetainPageMetadata() {
        val snapshot = event("""{"type":"snapshot","data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"recent","role":"user","content":"Hello"}],"historyCursor":"recent","hasOlderMessages":true}}""")
        val state = ChatState.NotStarted(ChatConversationData(loadingHistory = true)).receive(snapshot)
        assertEquals("recent", state.data.messages.single().id)
        assertEquals("recent", state.data.historyCursor)
        assertEquals(1L, state.data.historyPageRevision)
        assertEquals(state.data.historyPageRevision, state.receive(snapshot).data.historyPageRevision)
        assertTrue(state.data.hasOlderMessages)
        assertTrue(state.data.loadingHistory)
        val restored = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[],"historyCursor":"older","hasOlderMessages":true}}"""))
        assertEquals("older", restored.data.historyCursor)
        assertTrue(restored.data.hasOlderMessages)
    }

    @Test
    fun historySnapshotReplacesTheWindowBeforeAcknowledgementCompletesTheRequest() {
        val published = ChatState.Responding(ChatConversationData(activity = PiActivity.Working, loadingHistory = true, historyError = UiText.Literal("Retry"))).receive(
            event("""{"type":"snapshot","data":{"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"old","role":"user","content":"Earlier"},{"id":"new","role":"assistant","content":"Streaming"}],"historyCursor":"old","hasOlderMessages":true}}"""),
        )
        assertTrue(published.data.loadingHistory)
        val state = published.receive(event("""{"id":"test-response","type":"response","command":"load_history","success":true}"""))
        assertEquals(listOf("old", "new"), state.data.messages.map { it.id })
        assertEquals("old", state.data.historyCursor)
        assertEquals(1L, state.data.historyPageRevision)
        assertTrue(state.data.hasOlderMessages)
        assertEquals(false, state.data.loadingHistory)
        assertEquals(null, state.data.historyError)
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
        assertEquals(PiActivity.Idle, state.data.activity)
    }

    @Test
    fun historyFailureDoesNotReleaseAnActivePrompt() {
        val state = ChatState.Responding(ChatConversationData(activity = PiActivity.Working, loadingHistory = true,
            messages = listOf(ChatMessage(ChatRole.Assistant, "Still working")), historyCursor = "recent", hasOlderMessages = true))
        val failed = state.receive(event("""{"id":"test-response","type":"response","command":"load_history","success":false,"error":"Read failed"}"""))
        assertEquals(state.data.messages, failed.data.messages)
        assertEquals(state.data.historyCursor, failed.data.historyCursor)
        assertEquals(state.data.historyPageRevision, failed.data.historyPageRevision)
        assertEquals(state.data.hasOlderMessages, failed.data.hasOlderMessages)
        assertEquals(ChatPhase.Responding, chatPhaseOf(failed))
        assertEquals(PiActivity.Working, failed.data.activity)
        assertEquals(null, failed.data.error)
        assertEquals(UiText.Literal("Read failed"), failed.data.historyError)
        assertEquals(false, failed.data.loadingHistory)
    }

    @Test
    fun prependingHistoryPreservesVisibleRowKeys() {
        val recent = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"recent","role":"assistant","content":[{"type":"text","text":"Before"},{"type":"toolCall","id":"call"},{"type":"text","text":"After"}]}]}}"""))
        val expanded = recent.receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"older","role":"user","content":"Earlier"},{"id":"recent","role":"assistant","content":[{"type":"text","text":"Before"},{"type":"toolCall","id":"call"},{"type":"text","text":"After"}]}]}}"""))
        assertEquals(recent.data.messages.toChatItems(), expanded.data.messages.toChatItems().drop(1))
        assertEquals(recent.data.messages.toChatItems().size, recent.data.messages.toChatItems().map { it.key }.toSet().size)
    }

    @Test
    fun nativeSnapshotsReplacePartialTextWithTheFinalMessage() {
        val partial = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Hi"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working..."}}"""))
        assertEquals("Hi", chatMessageText(partial.data.messages.last()))
        assertEquals(ChatPhase.Responding, chatPhaseOf(partial))
        val done = partial.receive(event("""{"type":"snapshot","data":{"messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":"Hi there"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}"""))
        assertEquals(listOf(ChatMessage(ChatRole.User, "Hello"), ChatMessage(ChatRole.Assistant, "Hi there")), done.data.messages)
        assertEquals(ChatPhase.Ready, chatPhaseOf(done))
    }

    @Test
    fun sessionHistoryIncludesUserAssistantAndToolText() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"role":"user","content":"Hello"},{"role":"assistant","content":[{"type":"thinking","thinking":"hidden"},{"type":"text","text":"Hi"}]},{"role":"toolResult","content":[{"type":"text","text":"Done"}]}]}}"""))
        assertEquals(listOf("Hello", "Hi", "Done"), state.data.messages.map(::chatMessageText))
        assertEquals(ChatRole.Tool, state.data.messages.last().role)
    }

    @Test
    fun rejectedPendingPromptsRestoreTheNativeComposerState() {
        val ready = ChatState.Ready()
        var turn = conversationSubmission("prompt-1", ready, ChatPrompt("Run task", emptyList()))
        val received = turn.observe(turn.showIn(ready), event("""{"id":"prompt-1","type":"response","command":"prompt","success":false,"error":"Bad prompt"}""")).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Ready, chatPhaseOf(received))
        assertTrue(turn.complete)
    }

    @Test
    fun assistantErrorsAreVisibleInHistory() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[],"errorMessage":"Provider unavailable"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}"""))
        assertTrue(chatMessageText(state.data.messages.last()).contains("Provider unavailable"))
    }

    @Test
    fun historyGroupsToolsAndRetainsArgumentsOutputAndFailure() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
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
                ChatTool("a", "bash", "{\"command\":\"secret command\"}", "secret result", status = ChatToolStatus.Complete, details = ChatToolCallDetails.Command("secret command")),
                ChatTool("b", "read", "{}", "secret failure", status = ChatToolStatus.Failed),
            )),
            ChatRow.Message(ChatRole.Assistant, "Finished."),
        ), state.data.messages.toChatItems().map { it.row })
        assertEquals("secret result", chatMessageText(state.data.messages[2]))
        assertEquals("secret failure", chatMessageText(state.data.messages[3]))
    }

    @Test
    fun liveSnapshotsCountCallsBeforeResultsAndMatchRestoredHistory() {
        val calls = """{"role":"assistant","content":[{"type":"toolCall","id":"a","name":"bash","arguments":{}},{"type":"toolCall","id":"b","name":"read","arguments":{}}]}"""
        val results = """{"role":"toolResult","toolCallId":"a","content":"hidden"},{"role":"toolResult","toolCallId":"b","isError":true,"content":"failed"}"""
        val live = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"messages":[$calls],"historyCursor":null,"hasOlderMessages":false,"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working..."}}"""))
        assertEquals(2, (live.data.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.size)
        val complete = live.receive(event("""{"type":"snapshot","data":{"messages":[$calls,$results],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}"""))
        assertEquals(listOf(ChatToolStatus.Complete, ChatToolStatus.Failed), (complete.data.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.map { it.status })
        val restored = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"messages":[$calls,$results],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}"""))
        assertEquals(restored.data.messages.toChatItems().map { it.row }, complete.data.messages.toChatItems().map { it.row })
        assertEquals(3, complete.data.messages.size)
    }

    @Test
    fun textSeparatesToolGroupsAndPreservesOrderWithinMessages() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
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
        ), state.data.messages.toChatItems().map { it.row })
    }

    @Test
    fun resultOnlyHistoryCountsDistinctCallsIncludingFailures() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"role":"toolResult","toolCallId":"a","content":"hidden"},
            {"role":"toolResult","toolCallId":"a","content":"replayed"},
            {"role":"toolResult","toolCallId":"b","isError":true,"content":"failed"}
        ]}}"""))
        assertEquals(2, (state.data.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.size)
        val tools = (state.data.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools
        assertEquals(listOf("replayed", "failed"), tools.map { it.output })
        assertEquals(listOf(ChatToolStatus.Complete, ChatToolStatus.Failed), tools.map { it.status })
    }

    @Test
    fun screenshotResultsMatchTheirCallsAcrossOtherMessages() {
        val command = "/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs tap 12 34"
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"id":"result","role":"toolResult","toolCallId":"phone-call","toolName":"bash","content":[{"type":"text","text":"Captured"},{"type":"image","path":"/screenshots/phone.png","mimeType":"image/png"}]},
            {"id":"user","role":"user","content":"Continue"},
            {"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"bash","arguments":{"command":"$command"}}]},
            {"id":"answer","role":"assistant","content":"Done"}
        ]}}"""))

        assertEquals(3, state.data.messages.toChatItems().map { it.row }.size)
        assertEquals(ChatRow.Message(ChatRole.User, "Continue"), state.data.messages.toChatItems().map { it.row }.first())
        val tool = (state.data.messages.toChatItems().map { it.row }[1] as ChatRow.Tools).tools.single()
        assertEquals("bash", tool.name)
        assertEquals("{\"command\":\"$command\"}", tool.arguments)
        assertEquals("Captured", tool.output)
        assertEquals(listOf(ChatImage("/screenshots/phone.png", "image/png")), tool.images)
        assertEquals(ChatToolStatus.Complete, tool.status)
        assertEquals("message:call:tool:0", state.data.messages.toChatItems()[1].key)
    }

    @Test
    fun partialAndFinalToolSnapshotsKeepTheirRowKey() {
        val command = "/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs screenshot"
        val live = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"messages":[{"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"bash","arguments":{}}]}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working..."}}"""))
        val done = live.receive(event("""{"type":"snapshot","data":{"messages":[{"id":"call","role":"assistant","content":[{"type":"toolCall","id":"phone-call","name":"bash","arguments":{"command":"$command"}}]}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}"""))
        assertEquals(live.data.messages.toChatItems().single().key, done.data.messages.toChatItems().single().key)
        assertEquals(
            ChatTool("phone-call", "bash", "{\"command\":\"$command\"}", details = ChatToolCallDetails.Phone(emptyList(), includesScreenshot = true)),
            (done.data.messages.toChatItems().map { it.row }.single() as ChatRow.Tools).tools.single(),
        )
    }
}
