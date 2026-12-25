package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.conversationSubmission
import com.zoffl.android.bot.stateful.chat.observe
import com.zoffl.android.bot.stateful.chat.restoreDraft
import com.zoffl.android.bot.stateful.chat.showIn
import com.zoffl.android.bot.util.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

class PromptSubmissionTest {
    private val prompt = ChatPrompt("Explain this photo", listOf(ChatImage("/attachments/photo.png", "image/png")))
    private val nativePromptContent = """[{"type":"text","text":"Explain this photo"},{"type":"image","path":"/attachments/photo.png","mimeType":"image/png"}]"""
    private val history = listOf(ChatMessage(ChatRole.User, "Earlier question"), ChatMessage(ChatRole.Assistant, "Earlier answer"))

    @Test
    fun firstPromptIsVisibleBeforeAnyNativeResponse() {
        val initial = ChatState.Ready()
        val turn = conversationSubmission("send-1", initial, prompt)
        val pending = turn.showIn(initial)

        assertEquals(ChatPhase.Responding, chatPhaseOf(pending))
        assertEquals(PiActivity.Idle, pending.data.activity)
        assertEquals(listOf(ChatContent.Text(prompt.text), ChatContent.Image(prompt.images.single())), pending.data.messages.single().content)
        assertFalse(turn.accepted)
        assertFalse(turn.complete)
    }

    @Test
    fun acceptedPromptStaysVisibleUntilTheNativeUserMessageArrives() {
        val initial = ChatState.Ready()
        var turn = conversationSubmission("send-1", initial, prompt)
        var state = turn.showIn(initial)
        val pendingMessage = state.data.messages.single()
        state = turn.observe(state, event("""{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[]}}""")).also { turn = it.submission }.chat
        assertEquals(listOf(pendingMessage), state.data.messages)
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertFalse(turn.complete)

        val native = event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":true,"messages":[{"id":"native-user","role":"user","content":$nativePromptContent}]}}""")
        state = turn.observe(state, native).also { turn = it.submission }.chat
        state = turn.observe(state, native).also { turn = it.submission }.chat
        assertEquals(listOf("native-user"), state.data.messages.map { it.id })
        assertEquals(prompt.text, chatMessageText(state.data.messages.single()))
    }

    @Test
    fun anExpandedHistorySnapshotAndAcknowledgementKeepThePendingPromptVisible() {
        val initial = ChatState.Ready(ChatConversationData(messages = listOf(
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Recent question")), id = "recent-user"),
            ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Recent answer")), id = "recent-answer"),
        )))
        var turn = conversationSubmission("send-1", initial, prompt)
        var state = turn.showIn(initial)
        val pendingMessage = state.data.messages.last()
        val data = """{"historyCursor":"old-user","hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"id":"old-user","role":"user","content":"Old question"},{"id":"recent-user","role":"user","content":"Recent question"},{"id":"recent-answer","role":"assistant","content":"Recent answer"}]}"""
        state = turn.observe(state, event("""{"type":"snapshot","data":$data}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"id":"history-1","type":"response","command":"load_history","success":true}""")).also { turn = it.submission }.chat

        assertEquals(listOf("old-user", "recent-user", "recent-answer", pendingMessage.id), state.data.messages.map { it.id })
        assertEquals(pendingMessage, state.data.messages.last())
        assertFalse(turn.complete)
    }

    @Test
    fun failedDeliveryRemovesTheUnacceptedMessageAndRestoresTheDraft() {
        val initial = ChatState.Ready(ChatConversationData(messages = history))
        val turn = conversationSubmission("send-1", initial, prompt)
        val failed = turn.restoreDraft(turn.showIn(initial))

        assertEquals(history, failed.data.messages)
        assertFalse(turn.accepted)
    }

    @Test
    fun rejectedPromptsRestoreTextAndAttachmentsWithoutLosingTheConversation() {
        val initial = ChatState.Ready(ChatConversationData(messages = history))
        var turn = conversationSubmission("send-1", initial, prompt)

        val observation = turn.observe(turn.showIn(initial), event(
            """{"id":"send-1","type":"response","command":"prompt","success":false,"error":"Provider unavailable"}""",
        )).also { turn = it.submission }
        val rejected = observation.chat

        assertTrue(observation.rejected)
        assertEquals(history, rejected.data.messages)
        assertEquals(UiText.Literal("Provider unavailable"), rejected.data.error)
        assertEquals(ChatPhase.Ready, chatPhaseOf(rejected))
        assertEquals(PiActivity.Idle, rejected.data.activity)
        assertTrue(turn.complete)
    }

    @Test
    fun streamingAcceptanceDoesNotReleaseTheComposerBeforeTheAnswerFinishes() {
        val initial = ChatState.Ready(ChatConversationData(messages = history))
        var turn = conversationSubmission("send-1", initial, prompt)
        var state: ChatState = ChatState.Responding(initial.data)
        state = turn.observe(state, event("""{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":true,"messages":[{"id":"new-question","role":"user","content":$nativePromptContent},{"id":"answer","role":"assistant","content":"It shows"}]}}""")).also { turn = it.submission }.chat

        assertFalse(turn.complete)
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertEquals("It shows", chatMessageText(state.data.messages.last()))
        assertTrue(turn.accepted)

        val finalObservation = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"new-question","role":"user","content":$nativePromptContent},{"id":"answer","role":"assistant","content":"It shows a mountain."}]}}""")).also { turn = it.submission }
        state = finalObservation.chat

        assertTrue(turn.complete)
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
        assertEquals("It shows a mountain.", chatMessageText(state.data.messages.last()))
        assertFalse(finalObservation.rejected)
    }

    @Test
    fun acknowledgementsForOtherRequestsDoNotLoseTheUnsentPrompt() {
        val initial = ChatState.Ready(ChatConversationData(messages = history))
        var turn = conversationSubmission("send-1", initial, prompt)

        val pending = turn.showIn(initial)
        val state = turn.observe(pending, event(
            """{"id":"another-request","type":"response","command":"load_history","success":true}""",
        )).also { turn = it.submission }.chat

        assertFalse(turn.complete)
        assertFalse(turn.accepted)
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertEquals(pending.data.messages, state.data.messages)
    }

    @Test
    fun rejectedPromptsPreserveANewerNativeBusyOrRetryState() {
        for ((activity, metadata) in listOf("working" to "", "retrying" to "\"attempt\":2,\"delayMs\":1000,")) {
            val initial = ChatState.Ready(ChatConversationData(messages = history))
            var turn = conversationSubmission("send-1", initial, prompt)
            var state: ChatState = ChatState.Responding(initial.data)
            state = turn.observe(state, event("""{"type":"snapshot",${metadata}"data":{"model":{"provider":"deepseek","modelId":"deepseek-v4-pro"},"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"high","activity":"$activity","activityMessage":"Native $activity","isStreaming":false,"messages":[{"role":"assistant","content":"Native work"}]}}""")).also { turn = it.submission }.chat
            val native = state
            val observation = turn.observe(state, event("""{"id":"send-1","type":"response","command":"prompt","success":false,"error":"Request rejected"}""")).also { turn = it.submission }
            state = observation.chat
            assertEquals(chatPhaseOf(native), chatPhaseOf(state))
            assertEquals(native.data.activity, state.data.activity)
            assertEquals(native.data.activityMessage, state.data.activityMessage)
            assertEquals(native.data.agentBusy, state.data.agentBusy)
            assertEquals(native.data.model, state.data.model)
            assertEquals(native.data.messages.filterNot { it.id == "pending:send-1" }, state.data.messages)
            assertTrue(observation.rejected)
            assertTrue(turn.complete)
        }
    }

    @Test
    fun pendingPromptDoesNotClaimThatPiStartedWorking() {
        val initial = ChatState.Ready(ChatConversationData(messages = history))
        var turn = conversationSubmission("send-1", initial, prompt)
        val pending = turn.observe(ChatState.Responding(initial.data), event(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[]}}""",
        )).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Responding, chatPhaseOf(pending))
        assertEquals(PiActivity.Idle, pending.data.activity)
        assertFalse(turn.complete)
    }

    @Test
    fun rejectedPendingPromptRestoresTheMostRecentNativeIdleState() {
        val initial = ChatState.Ready(ChatConversationData(messages = history))
        var turn = conversationSubmission("send-1", initial, prompt)
        val pending = turn.observe(ChatState.Responding(initial.data), event(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"id":"source","role":"assistant","content":"Source answer"}]}}""",
        )).also { turn = it.submission }.chat
        val rejected = turn.observe(pending, event(
            """{"id":"send-1","type":"response","command":"prompt","success":false,"error":"Rejected"}""",
        )).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Ready, chatPhaseOf(rejected))
        assertEquals(PiActivity.Idle, rejected.data.activity)
        assertEquals("", rejected.data.activityMessage)
        assertEquals("Source answer", chatMessageText(rejected.data.messages.single()))
        assertTrue(turn.complete)
    }

    @Test
    fun acceptedPromptDoesNotEraseNewerNativeWork() {
        val initial = ChatState.Ready(ChatConversationData(messages = history))
        var turn = conversationSubmission("send-1", initial, prompt)
        val busy = turn.observe(ChatState.Responding(initial.data), event(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":true,"messages":[]}}""",
        )).also { turn = it.submission }.chat
        val acknowledged = turn.observe(busy, event(
            """{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""",
        )).also { turn = it.submission }.chat
        assertEquals(chatPhaseOf(busy), chatPhaseOf(acknowledged))
        assertEquals(busy.data.activity, acknowledged.data.activity)
        assertEquals(busy.data.agentBusy, acknowledged.data.agentBusy)
        assertFalse(turn.complete)
    }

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
}
