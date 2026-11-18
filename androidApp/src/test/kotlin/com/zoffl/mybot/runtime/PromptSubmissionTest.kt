package com.zoffl.mybot.runtime

import com.zoffl.mybot.stateful.chat.restoreDraft
import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.PiActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.stateful.chat.conversationSubmission

class PromptSubmissionTest {
    private val prompt = ChatPrompt("Explain this photo", listOf(ChatImage("/attachments/photo.png", "image/png")))
    private val nativePromptContent = """[{"type":"text","text":"Explain this photo"},{"type":"image","path":"/attachments/photo.png","mimeType":"image/png"}]"""
    private val history = listOf(ChatMessage(ChatRole.User, "Earlier question"), ChatMessage(ChatRole.Assistant, "Earlier answer"))

    @Test
    fun firstPromptIsVisibleBeforeAnyNativeResponse() {
        val initial = ChatState(phase = ChatPhase.Ready)
        val turn = conversationSubmission("send-1", initial, prompt)
        val pending = turn.showIn(initial)

        assertEquals(ChatPhase.Responding, pending.phase)
        assertEquals(PiActivity.Idle, pending.activity)
        assertEquals(listOf(ChatContent.Text(prompt.text), ChatContent.Image(prompt.images.single())), pending.messages.single().content)
        assertFalse(turn.accepted)
        assertFalse(turn.complete)
    }

    @Test
    fun acceptedPromptStaysVisibleUntilTheNativeUserMessageArrives() {
        val initial = ChatState(phase = ChatPhase.Ready)
        var turn = conversationSubmission("send-1", initial, prompt)
        var state = turn.showIn(initial)
        val pendingMessage = state.messages.single()
        state = turn.observe(state, event("""{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[]}}""")).also { turn = it.submission }.chat
        assertEquals(listOf(pendingMessage), state.messages)
        assertEquals(ChatPhase.Responding, state.phase)
        assertFalse(turn.complete)

        val native = event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":true,"messages":[{"id":"native-user","role":"user","content":$nativePromptContent}]}}""")
        state = turn.observe(state, native).also { turn = it.submission }.chat
        state = turn.observe(state, native).also { turn = it.submission }.chat
        assertEquals(listOf("native-user"), state.messages.map { it.id })
        assertEquals(prompt.text, state.messages.single().text)
    }

    @Test
    fun olderHistoryAndStatusResponsesKeepThePendingPromptVisible() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = listOf(
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Recent question")), id = "recent-user"),
            ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Recent answer")), id = "recent-answer"),
        ))
        var turn = conversationSubmission("send-1", initial, prompt)
        var state = turn.showIn(initial)
        val pendingMessage = state.messages.last()
        val data = """{"historyCursor":"old-user","hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"id":"old-user","role":"user","content":"Old question"},{"id":"recent-user","role":"user","content":"Recent question"},{"id":"recent-answer","role":"assistant","content":"Recent answer"}]}"""
        state = turn.observe(state, event("""{"id":"history-1","type":"response","command":"load_history","success":true,"data":$data}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"id":"state-1","type":"response","command":"get_state","success":true,"data":$data}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"type":"snapshot","data":$data}""")).also { turn = it.submission }.chat

        assertEquals(listOf("old-user", "recent-user", "recent-answer", pendingMessage.id), state.messages.map { it.id })
        assertEquals(pendingMessage, state.messages.last())
        assertFalse(turn.complete)
    }

    @Test
    fun failedDeliveryRemovesTheUnacceptedMessageAndRestoresTheDraft() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        val turn = conversationSubmission("send-1", initial, prompt)
        val failed = turn.restoreDraft(turn.showIn(initial))

        assertEquals(history, failed.messages)
        assertEquals(prompt, failed.rejectedPrompt)
    }

    @Test
    fun rejectedPromptsRestoreTextAndAttachmentsWithoutLosingTheConversation() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        var turn = conversationSubmission("send-1", initial, prompt)

        val rejected = turn.observe(turn.showIn(initial), event(
            """{"id":"send-1","type":"response","command":"prompt","success":false,"error":"Provider unavailable"}""",
        )).also { turn = it.submission }.chat

        assertEquals(prompt, rejected.rejectedPrompt)
        assertEquals(history, rejected.messages)
        assertEquals("Provider unavailable", rejected.error)
        assertEquals(ChatPhase.Ready, rejected.phase)
        assertEquals(PiActivity.Idle, rejected.activity)
        assertTrue(turn.complete)
    }

    @Test
    fun streamingAcceptanceDoesNotReleaseTheComposerBeforeTheAnswerFinishes() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        var turn = conversationSubmission("send-1", initial, prompt)
        var state = initial.copy(phase = ChatPhase.Responding)
        state = turn.observe(state, event("""{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""")).also { turn = it.submission }.chat
        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":true,"messages":[{"id":"new-question","role":"user","content":$nativePromptContent},{"id":"answer","role":"assistant","content":"It shows"}]}}""")).also { turn = it.submission }.chat

        assertFalse(turn.complete)
        assertEquals(ChatPhase.Responding, state.phase)
        assertEquals("It shows", state.messages.last().text)
        assertTrue(turn.accepted)

        state = turn.observe(state, event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[{"id":"new-question","role":"user","content":$nativePromptContent},{"id":"answer","role":"assistant","content":"It shows a mountain."}]}}""")).also { turn = it.submission }.chat

        assertTrue(turn.complete)
        assertEquals(ChatPhase.Ready, state.phase)
        assertEquals("It shows a mountain.", state.messages.last().text)
        assertNull(state.rejectedPrompt)
    }

    @Test
    fun acknowledgementsForOtherRequestsDoNotLoseTheUnsentPrompt() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        var turn = conversationSubmission("send-1", initial, prompt)

        val pending = turn.showIn(initial)
        val state = turn.observe(pending, event(
            """{"id":"another-request","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""",
        )).also { turn = it.submission }.chat

        assertFalse(turn.complete)
        assertFalse(turn.accepted)
        assertEquals(ChatPhase.Responding, state.phase)
        assertEquals(pending.messages, state.messages)
    }

    @Test
    fun rejectedPromptsPreserveANewerNativeBusyOrRetryState() {
        for ((activity, metadata) in listOf("working" to "", "retrying" to "\"attempt\":2,\"delayMs\":1000,")) {
            for (envelope in listOf("\"type\":\"snapshot\"", "\"id\":\"state-1\",\"type\":\"response\",\"command\":\"get_state\",\"success\":true")) {
                val initial = ChatState(phase = ChatPhase.Ready, messages = history)
                var turn = conversationSubmission("send-1", initial, prompt)
                var state = initial.copy(phase = ChatPhase.Responding)
                state = turn.observe(state, event("""{${envelope},${metadata}"data":{"model":{"provider":"deepseek","modelId":"deepseek-v4-pro"},"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"high","activity":"$activity","activityMessage":"Native $activity","isStreaming":false,"messages":[{"role":"assistant","content":"Native work"}]}}""")).also { turn = it.submission }.chat
                val native = state
                state = turn.observe(state, event("""{"id":"send-1","type":"response","command":"prompt","success":false,"error":"Request rejected"}""")).also { turn = it.submission }.chat
                assertEquals(native.phase, state.phase)
                assertEquals(native.activity, state.activity)
                assertEquals(native.activityMessage, state.activityMessage)
                assertEquals(native.agentBusy, state.agentBusy)
                assertEquals(native.model, state.model)
                assertEquals(native.messages.filterNot { it.id == "pending:send-1" }, state.messages)
                assertEquals(prompt, state.rejectedPrompt)
                assertTrue(turn.complete)
            }
        }
    }

    @Test
    fun pendingPromptDoesNotClaimThatPiStartedWorking() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        var turn = conversationSubmission("send-1", initial, prompt)
        val pending = turn.observe(initial.copy(phase = ChatPhase.Responding), event(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[]}}""",
        )).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Responding, pending.phase)
        assertEquals(PiActivity.Idle, pending.activity)
        assertFalse(turn.complete)
    }

    @Test
    fun rejectedPendingPromptRestoresTheMostRecentNativeIdleState() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        var turn = conversationSubmission("send-1", initial, prompt)
        val pending = turn.observe(initial.copy(phase = ChatPhase.Responding), event(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","isStreaming":false,"messages":[{"id":"source","role":"assistant","content":"Source answer"}]}}""",
        )).also { turn = it.submission }.chat
        val rejected = turn.observe(pending, event(
            """{"id":"send-1","type":"response","command":"prompt","success":false,"error":"Rejected"}""",
        )).also { turn = it.submission }.chat
        assertEquals(ChatPhase.Ready, rejected.phase)
        assertEquals(PiActivity.Idle, rejected.activity)
        assertEquals("", rejected.activityMessage)
        assertEquals("Source answer", rejected.messages.single().text)
        assertTrue(turn.complete)
    }

    @Test
    fun acceptedPromptDoesNotEraseNewerNativeWork() {
        val initial = ChatState(phase = ChatPhase.Ready, messages = history)
        var turn = conversationSubmission("send-1", initial, prompt)
        val busy = turn.observe(initial.copy(phase = ChatPhase.Responding), event(
            """{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","isStreaming":true,"messages":[]}}""",
        )).also { turn = it.submission }.chat
        val acknowledged = turn.observe(busy, event(
            """{"id":"send-1","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""",
        )).also { turn = it.submission }.chat
        assertEquals(busy.phase, acknowledged.phase)
        assertEquals(busy.activity, acknowledged.activity)
        assertEquals(busy.agentBusy, acknowledged.agentBusy)
        assertFalse(turn.complete)
    }

    private fun event(json: String) = decodeSessionEvent(json).assertSuccess()
}
