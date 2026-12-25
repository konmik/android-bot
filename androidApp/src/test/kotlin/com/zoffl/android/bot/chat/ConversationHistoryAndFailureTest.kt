package com.zoffl.android.bot.chat

import android.app.Application
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationHistoryAndFailureTest {
    @Test fun aFailedPromptWriteRestoresThePromptForRetry() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.session.rejectedPrompts.collect(rejected::add) }
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            transport.failDelivery = true
            transport.session.sendText("Please retry me").assertSuccess()
            runCurrent()
            val failed = transport.session.state.value.chat
            assertEquals(ChatPhase.Failed, chatPhaseOf(failed))
            assertEquals("Please retry me", rejected.lastOrNull()?.text)
            assertTrue(failed.data.messages.isEmpty())
        } finally { collector.cancel(); transport.session.retire() }
    }

    @Test fun aRejectedHistoryRequestKeepsTheSessionReadyForRetry() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.rejectCommands = true
            transport.session.loadOlder().assertFailure()
            runCurrent()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertFalse(transport.session.state.value.chat.data.loadingHistory)
            assertEquals(UiText.Literal("Pipe is closed"), transport.session.state.value.chat.data.historyError)
            transport.rejectCommands = false
            transport.session.loadOlder().assertSuccess()
            runCurrent()
            assertTrue(transport.session.state.value.chat.data.loadingHistory)
            assertEquals("older-page", transport.commands().last().stringValue("before"))
        } finally { transport.session.retire() }
    }

    @Test fun startupTimeoutFailsWithoutAFirstSnapshot() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            advanceTimeBy(60_001)
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            assertEquals(UiText.Literal("Could not start the session."), transport.session.state.value.chat.data.error)
        } finally { transport.session.retire() }
    }

    @Test fun fatalEventsFailAReadySession() = runTest {
        for (message in listOf("Agent crashed", null)) {
            val transport = ConversationCommandsFixture(testScheduler)
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.ready()
                runCurrent()
                transport.events.send(Result.Failure(message ?: "The agent session stopped."))
                runCurrent()
                assertEquals(UiText.Literal(message ?: "The agent session stopped."), transport.session.state.value.chat.data.error)
                assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            } finally { transport.session.retire() }
        }
    }

    @Test fun anImageOnlyPromptIsSentWithoutInventingText() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText(" ").assertFailure()
            val image = ChatImage("/workspace/photo.png", "image/png")
            transport.session.sendText("", listOf(image)).assertSuccess()
            runCurrent()
            val command = transport.commands().single { it.stringValue("type") == "prompt" }
            assertEquals("", command.stringValue("message"))
            assertEquals(image.path, command["images"]!!.jsonArray.single().jsonObject.stringValue("path"))
            assertEquals(image.mimeType, command["images"]!!.jsonArray.single().jsonObject.stringValue("mimeType"))
            assertEquals(listOf(ChatContent.Image(image)), transport.session.state.value.chat.data.messages.single().content)
        } finally { transport.session.retire() }
    }

    @Test fun historyLoadsWaitForStartupAndDoNotDuplicateAnActiveOrExhaustedPage() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        val savedTurn = listOf(transport.textMessage("user", "Saved turn", "saved-user"))
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            assertEquals(ChatPhase.Starting, chatPhaseOf(transport.session.state.value.chat))
            val loadingWhileStarting = async(start = CoroutineStart.UNDISPATCHED) { transport.session.loadOlder() }
            runCurrent()
            assertTrue(transport.commands().none { it.stringValue("type") == "load_history" })
            transport.publish(transport.snapshot(messages = savedTurn, historyCursor = "older-page", hasOlderMessages = true))
            loadingWhileStarting.await().assertSuccess()
            transport.session.loadOlder().assertFailure()
            runCurrent()
            val loading = transport.commands().single { it.stringValue("type") == "load_history" }
            assertEquals("older-page", loading.stringValue("before"))
            assertTrue(transport.session.state.value.chat.data.loadingHistory)
            transport.publish(transport.snapshot(messages = savedTurn, historyCursor = null, hasOlderMessages = false))
            runCurrent()
            assertTrue(transport.session.state.value.chat.data.loadingHistory)
            transport.acknowledge(loading)
            runCurrent()
            transport.session.loadOlder().assertSuccess()
            runCurrent()
            assertEquals(1, transport.commands().count { it.stringValue("type") == "load_history" })
            assertFalse(transport.session.state.value.chat.data.loadingHistory)
            assertFalse(transport.session.state.value.chat.data.hasOlderMessages)
        } finally { transport.session.retire() }
    }

    @Test fun fatalStartupEventsPreserveTheAgentErrorOrExplainTheFailure() = runTest {
        for (message in listOf("Conversation history is unavailable", null)) {
            val transport = ConversationCommandsFixture(testScheduler)
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.events.send(Result.Success(buildJsonObject {
                    put("type", "fatal")
                    if (message != null) put("error", message)
                }))
                runCurrent()
                assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
                assertEquals(UiText.Literal(message ?: "The agent session stopped."), transport.session.state.value.chat.data.error)
            } finally { transport.session.retire() }
        }
    }

    @Test fun anAlreadyActiveConversationCannotAcceptAnotherPromptDuringStartup() = runTest {
        for ((streaming, busy) in listOf(true to false, false to true)) {
            val transport = ConversationCommandsFixture(testScheduler)
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.publish(transport.snapshot(isStreaming = streaming, isBusy = busy, activity = "working"))
                runCurrent()
                assertEquals(ChatPhase.Responding, chatPhaseOf(transport.session.state.value.chat))
                transport.session.sendText("Wait for the active conversation").assertFailure()
                assertTrue(transport.commands().none { it.stringValue("type") == "prompt" })
            } finally { transport.session.retire() }
        }
    }

    @Test fun historyWithoutAPageCursorDoesNotSendAnIncompleteRequest() = runTest {
        val transport = ConversationCommandsFixture(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.publish(transport.snapshot(hasOlderMessages = true))
            runCurrent()
            transport.session.loadOlder().assertSuccess()
            runCurrent()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertFalse(transport.session.state.value.chat.data.loadingHistory)
            assertTrue(transport.commands().none { it.stringValue("type") == "load_history" })
        } finally { transport.session.retire() }
    }
}
