package com.zoffl.mybot.runtime

import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.CompactionReason
import com.zoffl.mybot.stateful.chat.CompletedAssistantMessage
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.gateway.runtime.receive

class SessionProtocolBoundariesTest {
    @Test
    fun omittedOptionalToolFieldsDoNotInventAnErrorOrToolAssociation() {
        val event = decodeSessionEvent("""{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[{"type":"text"},{"type":"toolCall","id":"tool-1"}],"errorMessage":" ","toolCallId":" "}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertSuccess()
        val message = ChatState().receive(event).messages.single()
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
            val event = decodeSessionEvent(snapshot("compacting", "\"reason\":\"$reason\",")).assertSuccess()
            val state = ChatState().receive(event)
            assertEquals(PiActivity.Compacting(expected), state.activity)
            assertEquals(ChatPhase.Responding, state.phase)
            assertTrue(state.agentBusy)
            assertEquals("Native progress", state.activityMessage)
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
        val accepted = decodeSessionEvent(snapshot("retrying", "\"attempt\":3,\"delayMs\":0,\"maxAttempts\":3,")).assertSuccess()
        val state = ChatState().receive(accepted)
        assertEquals(PiActivity.Retrying(3, 3, 0), state.activity)
        assertEquals(ChatPhase.Responding, state.phase)
    }

    @Test
    fun deferredResponsesAndRunningToolsRetainTheirNativeDetails() {
        val waiting = ChatState().receive(decodeSessionEvent(snapshot("waiting", "\"pollAt\":2500,")).assertSuccess())
        assertEquals(PiActivity.Waiting(2500), waiting.activity)
        assertEquals("Native progress", waiting.activityMessage)
        val running = waiting.receive(decodeSessionEvent(snapshot("running_tool", "\"toolName\":\"bash\",")).assertSuccess())
        assertEquals(PiActivity.RunningTool("bash"), running.activity)
        assertEquals(ChatPhase.Responding, running.phase)
        assertTrue(running.agentBusy)
        val idle = running.receive(decodeSessionEvent(snapshot("idle", "").replace("Native progress", "")).assertSuccess())
        assertEquals(PiActivity.Idle, idle.activity)
        assertEquals("", idle.activityMessage)
    }

    @Test
    fun assistantCompletionIsPublishedWithMessagesWhileTheRunIsBusy() {
        val source = snapshot("idle", "").replace("\"messages\":[]",
            """"messages":[{"id":"generation:task:0:100","role":"assistant","content":"Completed reply"}],"completedAssistantMessage":{"durableId":"entry:reply:0","messageId":"generation:task:0:100"}""")
        val completed = ChatState().receive(decodeSessionEvent(source).assertSuccess())
        assertEquals("generation:task:0:100", completed.messages.single().id)
        assertEquals(CompletedAssistantMessage("entry:reply:0", "generation:task:0:100"), completed.completedAssistantMessage)
        assertEquals(ChatPhase.Responding, completed.phase)

        val status = snapshot("idle", "").replace("\"type\":\"snapshot\"",
            """"type":"response","id":"state","command":"get_state","success":true""")
        val afterStatus = completed.receive(decodeSessionEvent(status).assertSuccess())
        assertEquals(completed.messages, afterStatus.messages)
        assertEquals(completed.completedAssistantMessage, afterStatus.completedAssistantMessage)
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
        val state = ChatState().receive(decodeSessionEvent(snapshot("retrying",
            "\"reason\":\"threshold\",\"attempt\":2,\"delayMs\":400,")).assertSuccess())
        assertEquals(PiActivity.Retrying(2, null, 400, CompactionReason.Threshold), state.activity)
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
        val event = decodeSessionEvent("""{"type":"snapshot","data":{"messages":[{"role":"assistant","content":[{"type":"image","mimeType":"image/png"},{"type":"image","path":"/photo.png"},{"type":"text","text":"Readable answer"}]}],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":false,"thinkingLevel":"off","activity":"idle","activityMessage":""}}""").assertSuccess()
        val state = ChatState().receive(event)
        assertEquals("Readable answer", state.messages.single().text)
        assertEquals(1, state.messages.single().content.size)
        assertFalse(state.agentBusy)
        assertEquals(ChatPhase.Ready, state.phase)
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
        assertFalse(decodeSessionEvent("""{"type":"response","id":"request","command":"prompt","success":false}""").assertSuccess().success)
        assertTrue(decodeSessionEvent("""{"type":"response","id":"request","command":"prompt","success":true}""").assertSuccess().success)
    }

    private fun snapshot(activity: String, metadata: String) =
        """{"type":"snapshot",${metadata}"data":{"messages":[],"historyCursor":null,"hasOlderMessages":false,"isStreaming":false,"isBusy":true,"thinkingLevel":"off","activity":"$activity","activityMessage":"Native progress"}}"""
}
