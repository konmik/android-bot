package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.CompactionReason
import com.zoffl.android.bot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.android.bot.gateway.runtime.DecodedWireEvent
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.decodeSessionEvent
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.receive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

class SessionProtocolBoundariesTest {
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
    fun omittedOptionalToolFieldsDoNotInventAnErrorOrToolAssociation() {
        val message = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[{"type":"text"},{"type":"toolCall","id":"tool-1"}],"errorMessage":" ","toolCallId":" "}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""")).data.messages.single()
        assertEquals(listOf(ChatContent.Text(""), ChatContent.ToolCall("tool-1", "", "")), message.content)
        assertEquals(null, message.toolCallId)
        assertFalse(message.isError)
    }

    @Test
    fun nullRequiredNativeStatusFieldsCannotPublishAnIncompleteSnapshot() {
        for (field in listOf("thinkingLevel", "activity", "activityMessage")) {
            val source = snapshot("idle", "").replace(
                when (field) {
                    "thinkingLevel" -> "\"thinkingLevel\":\"off\""
                    "activity" -> "\"activity\":\"idle\""
                    else -> "\"activityMessage\":\"Native progress\""
                }, "\"$field\":null")
            assertTrue(decodeSessionEvent(source).assertFailure().contains(field))
        }
    }

    @Test
    fun automaticCompactionReasonsRestoreTheirNativeStatus() {
        for ((reason, expected) in listOf("overflow" to CompactionReason.Overflow, "threshold" to CompactionReason.Threshold)) {
            val state = ChatState.NotStarted().receive(event(snapshot("compacting", "\"reason\":\"$reason\",")))
            assertEquals(PiActivity.Compacting(expected), state.data.activity)
            assertEquals(ChatPhase.Responding, chatPhaseOf(state))
            assertTrue(state.data.agentBusy)
            assertEquals("Native progress", state.data.activityMessage)
        }
    }

    @Test
    fun retryBoundsRejectInvalidProgressButAllowAnImmediateFinalAttempt() {
        for (metadata in listOf(
            "\"attempt\":0,\"delayMs\":1,",
            "\"attempt\":-1,\"delayMs\":1,",
            "\"attempt\":1,\"delayMs\":-1,",
            "\"attempt\":1,\"delayMs\":0,\"maxAttempts\":0,",
            "\"attempt\":1,\"delayMs\":0,\"maxAttempts\":-1,",
        )) {
            assertTrue(decodeSessionEvent(snapshot("retrying", metadata)).assertFailure().contains("retry state"))
        }
        val state = ChatState.NotStarted().receive(event(snapshot("retrying", "\"attempt\":3,\"delayMs\":0,\"maxAttempts\":3,")))
        assertEquals(PiActivity.Retrying(3, 3, 0), state.data.activity)
        assertEquals(ChatPhase.Responding, chatPhaseOf(state))
    }

    @Test
    fun deferredResponsesAndRunningToolsRetainTheirNativeDetails() {
        val waiting = ChatState.NotStarted().receive(event(snapshot("waiting", "\"pollAt\":2500,")))
        assertEquals(PiActivity.Waiting(2500), waiting.data.activity)
        assertEquals("Native progress", waiting.data.activityMessage)
        val running = waiting.receive(event(snapshot("running_tool", "\"toolName\":\"bash\",")))
        assertEquals(PiActivity.RunningTool("bash"), running.data.activity)
        assertEquals(ChatPhase.Responding, chatPhaseOf(running))
        assertTrue(running.data.agentBusy)
        val idle = running.receive(event(snapshot("idle", "").replace("Native progress", "")))
        assertEquals(PiActivity.Idle, idle.data.activity)
        assertEquals("", idle.data.activityMessage)
    }

    @Test
    fun assistantCompletionIsPublishedWithMessagesWhileTheRunIsBusy() {
        val source = snapshot("idle", "").replace("\"messages\":[]",
            """"messages":[{"id":"generation:task:0:100","role":"assistant","content":"Completed reply"}],"completedAssistantMessage":{"durableId":"entry:reply:0","messageId":"generation:task:0:100"}""")
        val completed = ChatState.NotStarted().receive(event(source))
        assertEquals("generation:task:0:100", completed.data.messages.single().id)
        assertEquals(CompletedAssistantMessage("entry:reply:0", "generation:task:0:100"), completed.data.completedAssistantMessage)
        assertEquals(ChatPhase.Responding, chatPhaseOf(completed))

        val reply = """{"type":"response","id":"history","command":"load_history","success":true}"""
        val acknowledged = completed.receive(event(reply))
        assertEquals(completed.data.messages, acknowledged.data.messages)
        assertEquals(completed.data.completedAssistantMessage, acknowledged.data.completedAssistantMessage)
    }

    @Test
    fun deferredResponsesAndRunningToolsRejectIncompleteDetails() {
        for (metadata in listOf("", "\"pollAt\":null,", "\"pollAt\":-1,")) {
            assertTrue(decodeSessionEvent(snapshot("waiting", metadata)).assertFailure().contains("deferred response state"))
        }
        for (metadata in listOf("", "\"toolName\":null,", "\"toolName\":\"\",", "\"toolName\":\" \",")) {
            assertTrue(decodeSessionEvent(snapshot("running_tool", metadata)).assertFailure().contains("running tool state"))
        }
    }

    @Test
    fun compactionRetriesRetainTheirReasonAndRejectUnknownReasons() {
        val state = ChatState.NotStarted().receive(event(snapshot("retrying",
            "\"reason\":\"threshold\",\"attempt\":2,\"delayMs\":400,")))
        assertEquals(PiActivity.Retrying(2, null, 400, CompactionReason.Threshold), state.data.activity)
        assertTrue(decodeSessionEvent(snapshot("retrying",
            "\"reason\":\"unknown\",\"attempt\":2,\"delayMs\":400,")).assertFailure().contains("compaction reason"))
    }

    @Test
    fun blankResponseIdentifiersAndCommandsCannotAcknowledgeRequests() {
        for (id in listOf("", " ", "\t")) {
            val escaped = if (id == "\t") "\\t" else id
            assertTrue(decodeSessionEvent("""{"type":"response","id":"$escaped","command":"prompt","success":true}""")
                .assertFailure().contains("request ID"))
        }
        for (command in listOf("", " ")) {
            assertTrue(decodeSessionEvent("""{"type":"response","id":"send","command":"$command","success":true}""")
                .assertFailure().contains("command"))
        }
    }

    @Test
    fun incompleteImageBlocksDoNotInventAttachmentsOrDiscardReadableText() {
        val state = ChatState.NotStarted().receive(event("""{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[{"type":"image","mimeType":"image/png"},{"type":"image","path":"/photo.png"},{"type":"text","text":"Readable answer"}]}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}"""))
        assertEquals("Readable answer", chatMessageText(state.data.messages.single()))
        assertEquals(1, state.data.messages.single().content.size)
        assertFalse(state.data.agentBusy)
        assertEquals(ChatPhase.Ready, chatPhaseOf(state))
    }

    @Test
    fun nonobjectSessionFramesAreRejectedBeforeTheyCanChangeConversationState() {
        for (source in listOf("null", "[]", "42", "true", "\"snapshot\"")) {
            assertTrue(decodeSessionEvent(source).assertFailure().isNotBlank())
        }
    }

    @Test
    fun nativeStateRequiresAnObjectAndEveryRequiredStateField() {
        for (source in listOf("""{"type":"snapshot"}""", """{"type":"snapshot","data":null}""",
            """{"type":"snapshot","data":[]}""", """{"type":"snapshot","data":"state"}""",
            """{"type":"snapshot","data":{}}""")) {
            assertTrue(decodeSessionEvent(source).assertFailure().isNotBlank())
        }
    }

    @Test
    fun aResponseMustExplicitlyReportWhetherItsCommandSucceeded() {
        assertTrue(decodeSessionEvent("""{"type":"response","id":"request","command":"prompt"}""").assertFailure().contains("result"))
        assertFalse((decodeSessionEvent("""{"type":"response","id":"request","command":"prompt","success":false}""").assertSuccess() as DecodedWireEvent.Response).success)
        assertTrue((decodeSessionEvent("""{"type":"response","id":"request","command":"prompt","success":true}""").assertSuccess() as DecodedWireEvent.Response).success)
    }

    private fun snapshot(activity: String, metadata: String) =
        """{"type":"snapshot",${metadata}"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,"thinkingLevel":"off","activity":"$activity","activityMessage":"Native progress"}}"""
}
