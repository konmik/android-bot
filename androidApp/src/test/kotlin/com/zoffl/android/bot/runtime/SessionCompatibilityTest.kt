package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.CompactionReason
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.ThinkingLevel
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatRow
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.receive
import com.zoffl.android.bot.stateful.chat.toChatItems
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.appJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

class SessionCompatibilityTest {
    @Test
    fun rejectsIncompleteSnapshots() {
        val supplied = appJson.parseToJsonElement("""{"type":"snapshot","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").jsonObject
        for (field in listOf("messages", "historyCursor", "hasOlderMessages", "isStreaming", "isBusy", "thinkingLevel", "activity", "activityMessage")) {
            val incomplete = JsonObject(supplied + ("data" to JsonObject(supplied.getValue("data").jsonObject - field)))
            decodeSessionEvent(incomplete.toString()).assertFailure()
        }
    }

    @Test
    fun rejectsUnknownThinkingAndCompactionStates() {
        for (data in listOf(
            """"thinkingLevel":"future","activity":"idle","activityMessage":""""",
            """"thinkingLevel":"off","activity":"future","activityMessage":""""",
            """"thinkingLevel":"off","activity":"compacting","activityMessage":"Compacting..."""",
        )) {
            decodeSessionEvent("""{"type":"snapshot","reason":"future","data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,$data}}""").assertFailure()
        }
    }

    @Test
    fun commandAcknowledgementsCanOmitConversationState() {
        for (command in listOf("load_history", "abort", "clear", "set_model")) {
            val reply = decodeSessionEvent("""{"id":"test-response","type":"response","command":"$command","success":true}""").assertSuccess() as DecodedWireEvent.Response
            assertTrue(reply.success)
            assertEquals(command, reply.command)
        }
        val promptReply = decodeSessionEvent("""{"id":"test-response","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""").assertSuccess() as DecodedWireEvent.Response
        assertTrue(promptReply.success)
    }

    @Test
    fun missingResponseMetadataCannotInventARequestResult() {
        val supplied = appJson.parseToJsonElement("""{"id":"test-response","type":"response","command":"set_model","success":true,"data":{}}""").jsonObject
        for (field in listOf("id", "command", "success")) {
            decodeSessionEvent(JsonObject(supplied - field).toString()).assertFailure()
        }
    }

    @Test
    fun rejectsMalformedMessagesAndMissingToolCallIds() {
        for (message in listOf("{}", """{"role":"assistant"}""", """{"role":"assistant","content":42}""",
            """{"role":"assistant","content":{}}""", """{"role":"assistant","content":[null]}""",
            """{"role":"assistant","content":[{}]}""", """{"role":"assistant","content":[{"type":"toolCall"}]}""")) {
            decodeSessionEvent("""{"type":"snapshot","data":{"messages":[$message],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertFailure()
        }
    }

    @Test
    fun retrySnapshotsKeepAnUnreportedLimitUnknown() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","attempt":2,"delayMs":1500,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,"thinkingLevel":"off","activity":"retrying","activityMessage":"Retrying (attempt 2): native error"}}"""))
        val retry = state.data.activity as PiActivity.Retrying
        assertEquals(2, retry.attempt)
        assertEquals(null, retry.maxAttempts)
        assertEquals(1500L, retry.delayMs)
        val supplied = appJson.parseToJsonElement("""{"type":"snapshot","attempt":2,"delayMs":1500,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,"thinkingLevel":"off","activity":"retrying","activityMessage":"Retrying (attempt 2): source error"}}""").jsonObject
        for (field in listOf("attempt", "delayMs")) {
            decodeSessionEvent(JsonObject(supplied - field).toString()).assertFailure()
        }
    }

    @Test
    fun savedConversationsAcceptPlainTextAndStructuredAnswersWithoutShowingPrivateReasoning() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"role":"system","content":"Private system instructions"},
            {"role":"user","content":"What changed?"},
            {"role":"assistant","content":[{"type":"thinking","thinking":"Private reasoning"},{"type":"text","text":"The tests improved."}]}
        ]}}"""))

        assertEquals(listOf(ChatRow.Message(ChatRole.User, "What changed?"),
            ChatRow.Message(ChatRole.Assistant, "The tests improved.")), state.data.messages.toChatItems().map { it.row })
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
    }

    @Test
    fun unrecognizedAgentEventsDoNotEraseTheConversationOrReleaseAnActivePrompt() {
        assertEquals(DecodedWireEvent.Ignored, decodeSessionEvent("""{"type":"future_agent_event","extra":"new protocol information"}""").assertSuccess())
    }

    @Test
    fun historyFailureCanBeRetriedWithoutReleasingTheCurrentAnswer() {
        val initial = ChatState.Responding(ChatConversationData(activity = PiActivity.Working, loadingHistory = true,
            messages = listOf(ChatMessage(ChatRole.Assistant, "Current answer")), historyCursor = "recent", hasOlderMessages = true))

        val failed = initial.receive(event("""{"id":"test-response","type":"response","command":"load_history","success":false}"""))

        assertFalse(failed.data.loadingHistory)
        assertEquals(UiText.Resource(R.string.chat_error_load_older_messages), failed.data.historyError)
        assertEquals(listOf(ChatRow.Message(ChatRole.Assistant, "Current answer")), failed.data.messages.toChatItems().map { it.row })
        assertEquals("recent", failed.data.historyCursor)
        assertTrue(failed.data.hasOlderMessages)
        assertEquals(ChatPhase.Responding, chatPhaseOf(failed))

        val retried = failed.withData(failed.data.copy(loadingHistory = true)).receive(event("""{"type":"snapshot","data":{"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working...","messages":[
            {"role":"user","content":"Earlier question"},{"role":"assistant","content":"Current answer"}
        ],"historyCursor":"earlier","hasOlderMessages":false}}""")).receive(
            event("""{"id":"test-response","type":"response","command":"load_history","success":true}"""),
        )

        assertEquals(listOf("Earlier question", "Current answer"), retried.data.messages.map(::chatMessageText))
        assertEquals("earlier", retried.data.historyCursor)
        assertFalse(retried.data.hasOlderMessages)
        assertFalse(retried.data.loadingHistory)
        assertEquals(null, retried.data.historyError)
        assertEquals(ChatPhase.Responding, chatPhaseOf(retried))
        assertEquals(PiActivity.Working, retried.data.activity)
    }

    @Test
    fun reconnectingDuringSummarizationRestoresItsStatusAndConversation() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","reason":"manual","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"compacting","activityMessage":"Compacting (manual)...","isBusy":true,
            "messages":[{"role":"user","content":"Summarize this conversation"}]}}"""))

        assertEquals(PiActivity.Compacting(CompactionReason.Manual), state.data.activity)
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertTrue(state.data.agentBusy)
        assertEquals(listOf(ChatRow.Message(ChatRole.User, "Summarize this conversation")), state.data.messages.toChatItems().map { it.row })
    }

    @Test
    fun reconnectingDuringRetryRestoresProgressAndKeepsTheComposerBusy() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","attempt":2,"maxAttempts":4,"delayMs":2500,
            "data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"retrying","activityMessage":"Retrying (attempt 2): native error","isBusy":true,"messages":[{"role":"user","content":"Try again"}]}}"""))

        val retry = state.data.activity as PiActivity.Retrying
        assertEquals(2, retry.attempt)
        assertEquals(4, retry.maxAttempts)
        assertEquals(2500L, retry.delayMs)
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
        assertTrue(state.data.agentBusy)
        assertEquals("Try again", chatMessageText(state.data.messages.single()))
    }

    @Test
    fun aHistoryReplyCannotReplaceThePublishedModelEffortOrMessages() {
        val state = ChatState.NotStarted(ChatConversationData(loadingHistory = true)).receive(event("""{"type":"snapshot","data":{"model":{"provider":"pi","modelId":"current"},"modelName":"Current Model","messages":[{"role":"assistant","content":"Saved answer"}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"activity":"working","activityMessage":"Working...","thinkingLevel":"max","isBusy":true}}"""))
        val acknowledged = state.receive(event("""{"id":"test-response","type":"response","command":"load_history","success":true,"data":{"model":{"provider":"pi","modelId":"older"},"modelName":"Older Model","messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"activity":"idle","activityMessage":"","thinkingLevel":"off","isBusy":false}}"""))

        assertEquals("Current Model", acknowledged.data.modelName)
        assertEquals(ThinkingLevel.Max, acknowledged.data.thinkingLevel)
        assertTrue(acknowledged.data.agentBusy)
        assertFalse(acknowledged.data.loadingHistory)
        assertEquals(listOf(ChatRow.Message(ChatRole.Assistant, "Saved answer")), acknowledged.data.messages.toChatItems().map { it.row })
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
