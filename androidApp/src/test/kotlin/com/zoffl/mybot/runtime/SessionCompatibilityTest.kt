package com.zoffl.mybot.runtime

import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatRow
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.CompactionReason
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.gateway.settings.ModelRef
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.receive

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
    fun incompleteStateRepliesAreNotAcceptedAsSuccessfulConversationReads() {
        for (command in listOf("get_state", "get_messages", "load_history")) {
            decodeSessionEvent("""{"id":"test-response","type":"response","command":"$command","success":true,"data":{}}""").assertFailure()
        }
        assertTrue(decodeSessionEvent("""{"id":"test-response","type":"response","command":"set_model","success":true,"data":{}}""").assertSuccess().success)
        assertEquals("accepted", decodeSessionEvent("""{"id":"test-response","type":"response","command":"prompt","success":true,"data":{"disposition":"accepted"}}""").assertSuccess().data?.disposition)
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
        val state = ChatState().receive(event("""{"type":"snapshot","attempt":2,"delayMs":1500,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,"thinkingLevel":"off","activity":"retrying","activityMessage":"Retrying (attempt 2): native error"}}"""))
        val retry = state.activity as PiActivity.Retrying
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
        val state = ChatState().receive(event("""{"type":"snapshot","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":"","messages":[
            {"role":"system","content":"Private system instructions"},
            {"role":"user","content":"What changed?"},
            {"role":"assistant","content":[{"type":"thinking","thinking":"Private reasoning"},{"type":"text","text":"The tests improved."}]}
        ]}}"""))

        assertEquals(listOf(ChatRow.Message(ChatRole.User, "What changed?"),
            ChatRow.Message(ChatRole.Assistant, "The tests improved.")), state.rows)
        assertEquals(ChatPhase.Ready, state.phase)
    }

    @Test
    fun unrecognizedAgentEventsDoNotEraseTheConversationOrReleaseAnActivePrompt() {
        val state = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working,
            messages = listOf(ChatMessage(ChatRole.User, "Keep working")))

        val updated = state.receive(event("""{"type":"future_agent_event","extra":"new protocol information"}"""))

        assertEquals(listOf(ChatRow.Message(ChatRole.User, "Keep working")), updated.rows)
        assertEquals(ChatPhase.Responding, updated.phase)
        assertEquals(PiActivity.Working, updated.activity)
    }

    @Test
    fun startupRejectionShowsAnErrorWithoutDiscardingSavedMessages() {
        val state = ChatState(messages = listOf(ChatMessage(ChatRole.User, "Saved question")))

        val failed = state.receive(event("""{"id":"test-response","type":"response","command":"get_messages","success":false,"error":"Session unavailable"}"""))

        assertEquals(ChatPhase.Failed, failed.phase)
        assertEquals("Session unavailable", failed.error)
        assertEquals(listOf(ChatRow.Message(ChatRole.User, "Saved question")), failed.rows)
    }

    @Test
    fun historyFailureCanBeRetriedWithoutReleasingTheCurrentAnswer() {
        val initial = ChatState(phase = ChatPhase.Responding, activity = PiActivity.Working, loadingHistory = true,
            messages = listOf(ChatMessage(ChatRole.Assistant, "Current answer")), historyCursor = "recent", hasOlderMessages = true)

        val failed = initial.receive(event("""{"id":"test-response","type":"response","command":"load_history","success":false}"""))

        assertFalse(failed.loadingHistory)
        assertEquals("Could not load older messages.", failed.historyError)
        assertEquals(listOf(ChatRow.Message(ChatRole.Assistant, "Current answer")), failed.rows)
        assertEquals("recent", failed.historyCursor)
        assertTrue(failed.hasOlderMessages)
        assertEquals(ChatPhase.Responding, failed.phase)

        val retried = failed.copy(loadingHistory = true).receive(event("""{"id":"test-response","type":"response","command":"load_history","success":true,"data":{"isStreaming":true,"isBusy":true,"thinkingLevel":"off","activity":"working","activityMessage":"Working... (esc to abort)","messages":[
            {"role":"user","content":"Earlier question"},{"role":"assistant","content":"Current answer"}
        ],"historyCursor":"earlier","hasOlderMessages":false}}"""))

        assertEquals(listOf("Earlier question", "Current answer"), retried.messages.map { it.text })
        assertEquals("earlier", retried.historyCursor)
        assertFalse(retried.hasOlderMessages)
        assertFalse(retried.loadingHistory)
        assertEquals(null, retried.historyError)
        assertEquals(ChatPhase.Responding, retried.phase)
        assertEquals(PiActivity.Working, retried.activity)
    }

    @Test
    fun reconnectingDuringSummarizationRestoresItsStatusAndConversation() {
        val state = ChatState().receive(event("""{"type":"snapshot","reason":"manual","data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"compacting","activityMessage":"Compacting (manual)...","isBusy":true,
            "messages":[{"role":"user","content":"Summarize this conversation"}]}}"""))

        assertEquals(PiActivity.Compacting(CompactionReason.Manual), state.activity)
        assertEquals(ChatPhase.Responding, state.phase)
        assertTrue(state.agentBusy)
        assertEquals(listOf(ChatRow.Message(ChatRole.User, "Summarize this conversation")), state.rows)
    }

    @Test
    fun reconnectingDuringRetryRestoresProgressAndKeepsTheComposerBusy() {
        val state = ChatState().receive(event("""{"type":"snapshot","attempt":2,"maxAttempts":4,"delayMs":2500,
            "data":{"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"thinkingLevel":"off","activity":"retrying","activityMessage":"Retrying (attempt 2): native error","isBusy":true,"messages":[{"role":"user","content":"Try again"}]}}"""))

        val retry = state.activity as PiActivity.Retrying
        assertEquals(2, retry.attempt)
        assertEquals(4, retry.maxAttempts)
        assertEquals(2500L, retry.delayMs)
        assertEquals(ChatPhase.Responding, state.phase)
        assertTrue(state.agentBusy)
        assertEquals("Try again", state.messages.single().text)
    }

    @Test
    fun refreshingAgentSettingsDoesNotDiscardChatHistory() {
        val state = ChatState(phase = ChatPhase.Ready, messages = listOf(ChatMessage(ChatRole.Assistant, "Saved answer")))

        val refreshed = state.receive(event("""{"id":"test-response","type":"response","command":"get_state","success":true,"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"activity":"working","activityMessage":"Working... (esc to abort)","thinkingLevel":"max","isBusy":true}}"""))

        assertEquals(ThinkingLevel.Max, refreshed.thinkingLevel)
        assertTrue(refreshed.agentBusy)
        assertEquals(listOf(ChatRow.Message(ChatRole.Assistant, "Saved answer")), refreshed.rows)
    }

    private fun event(json: String) = decodeSessionEvent(json).assertSuccess()
}
