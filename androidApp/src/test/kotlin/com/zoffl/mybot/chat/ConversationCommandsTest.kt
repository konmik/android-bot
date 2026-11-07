package com.zoffl.mybot.chat

import kotlinx.serialization.json.jsonObject

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import java.io.InputStream
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.gateway.runtime.SessionMessage
import com.zoffl.mybot.gateway.runtime.SessionContent
import com.zoffl.mybot.util.appJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationCommandsTest {
    @Test fun stopFollowsThePromptAndUsesItsAuthoritativeReplyEvenBeforeNativeAcceptance() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            assertTrue(transport.session.send("Original instruction"))
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            runCurrent()
            assertEquals(ChatControl.Stop, transport.session.state.value.chat.pendingControl)
            assertFalse(transport.session.send("A conflicting prompt"))
            assertFalse(transport.session.steer("A conflicting steer"))
            assertFalse(transport.session.control(ChatControl.Stop))
            runCurrent()
            assertEquals(listOf("prompt", "abort"), transport.commands().takeLast(2).map { it.type })
            val stop = transport.commands().last()
            transport.events.send(appJson.encodeToString(SessionEvent(id = stop.id, type = "response", command = "abort", success = true,
                data = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "", messages = listOf(
                    SessionMessage("user", listOf(SessionContent("text", text = "Original instruction")), id = "native-user"))))))
            runCurrent()
            assertTrue(stopping.await())
            assertEquals(ChatPhase.Ready, transport.session.state.value.chat.phase)
            assertEquals(null, transport.session.state.value.chat.pendingControl)
            assertEquals(listOf("Original instruction"), transport.session.state.value.chat.messages.map { it.text })
            assertTrue(transport.session.send("Continue in the same conversation"))
        } finally { transport.session.close() }
    }

    @Test fun clearWaitsForItsMatchingReplyAndClearsOnlyAuthoritativeHistory() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            transport.busy()
            runCurrent()
            assertFalse(transport.session.control(ChatControl.Clear))
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            runCurrent()
            val stop = transport.commands().last()
            val saved = SessionMessage("user", listOf(SessionContent("text", text = "Saved message")), id = "saved")
            transport.events.send(appJson.encodeToString(SessionEvent(id = stop.id, type = "response", command = "abort", success = true,
                data = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "", messages = listOf(saved)))))
            runCurrent()
            assertTrue(stopping.await())
            val clearing = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Clear) }
            assertEquals(listOf("Saved message"), transport.session.state.value.chat.messages.map { it.text })
            assertFalse(transport.session.send("A conflicting prompt"))
            runCurrent()
            val clear = transport.commands().last()
            val empty = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
            transport.events.send(appJson.encodeToString(SessionEvent(id = "another-request", type = "response", command = "clear", success = true, data = empty)))
            runCurrent()
            assertFalse(clearing.isCompleted)
            assertEquals(listOf("Saved message"), transport.session.state.value.chat.messages.map { it.text })
            transport.events.send(appJson.encodeToString(SessionEvent(id = clear.id, type = "response", command = "clear", success = true, data = empty)))
            runCurrent()
            assertTrue(clearing.await())
            assertTrue(transport.session.state.value.chat.messages.isEmpty())
            assertEquals(ChatPhase.Ready, transport.session.state.value.chat.phase)
            assertFalse(transport.session.state.value.chat.hasOlderMessages)
            assertTrue(transport.session.send("A fresh context in the same session"))
        } finally { transport.session.close() }
    }

    @Test fun failedControlsPreserveHistoryAndReleaseAdmission() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            transport.busy()
            runCurrent()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            runCurrent()
            val command = transport.commands().last()
            transport.events.send(appJson.encodeToString(SessionEvent(id = command.id, type = "response", command = "abort", success = false, error = "Stop rejected")))
            runCurrent()
            assertFalse(stopping.await())
            assertEquals(ChatPhase.Responding, transport.session.state.value.chat.phase)
            assertEquals(listOf("Original instruction"), transport.session.state.value.chat.messages.map { it.text })
            assertEquals(null, transport.session.state.value.chat.pendingControl)
            assertEquals("Stop rejected", transport.session.state.value.chat.error)
        } finally { transport.session.close() }
    }

    @Test fun stoppingPreservesAPromptRejectedBeforeTheAbortReply() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            assertTrue(transport.session.send("Recover this prompt"))
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            runCurrent()
            val prompt = transport.commands().single { it.type == "prompt" }
            val stop = transport.commands().single { it.type == "abort" }
            transport.events.send(appJson.encodeToString(SessionEvent(id = prompt.id, type = "response", command = "prompt", success = false, error = "Prompt rejected")))
            transport.events.send(appJson.encodeToString(SessionEvent(id = stop.id, type = "response", command = "abort", success = true,
                data = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = ""))))
            runCurrent()
            assertTrue(stopping.await())
            assertEquals("Recover this prompt", transport.session.state.value.chat.rejectedPrompt?.text)
            assertEquals(ChatPhase.Ready, transport.session.state.value.chat.phase)
        } finally { transport.session.close() }
    }

    @Test fun cancellingAControlWaiterDoesNotCancelItsSessionOwnedTimeout() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            transport.busy()
            runCurrent()
            val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            runCurrent()
            stopping.cancelAndJoin()
            advanceTimeBy(60_001)
            runCurrent()
            assertEquals(ChatPhase.Failed, transport.session.state.value.chat.phase)
            assertEquals(null, transport.session.state.value.chat.pendingControl)
            assertEquals("The chat control request timed out.", transport.session.state.value.chat.error)
        } finally { transport.session.close() }
    }

    @Test fun steeringRequiresNativeBusyStateAndTracksAcknowledgementsById() = runTest {
        val transport = Commands(testScheduler)
        try {
            assertFalse(transport.session.steer("Wait for startup"))
            runCurrent()
            transport.ready()
            runCurrent()
            assertFalse(transport.session.steer("Not busy"))
            assertTrue(transport.session.send("Original instruction"))
            assertFalse(transport.session.steer("Wait for the native run"))
            runCurrent()
            val original = transport.commands().single { it.type == "prompt" }
            transport.events.send(appJson.encodeToString(SessionEvent(id = original.id, type = "response", command = "prompt", success = true)))
            transport.busy()
            runCurrent()
            assertFalse(transport.session.steer(" "))
            val image = ChatImage("/workspace/photo.png", "image/png")
            val before = transport.session.state.value.chat.messages
            assertTrue(transport.session.steer("  Follow this instead  ", listOf(image)))
            assertFalse(transport.session.steer("Do not overwrite pending steering"))
            runCurrent()
            val steering = transport.commands().single { it.type == "steer" }
            assertEquals("  Follow this instead  ", steering.message)
            assertEquals(image.path, steering.images.single().path)
            assertEquals(image.mimeType, steering.images.single().mimeType)
            assertEquals(before, transport.session.state.value.chat.messages)
            transport.events.send(appJson.encodeToString(SessionEvent(id = "unrelated", type = "response", command = "steer", success = true)))
            runCurrent()
            assertFalse(transport.session.steer("Still awaiting acknowledgement"))
            transport.events.send(appJson.encodeToString(SessionEvent(id = steering.id, type = "response", command = "steer", success = true)))
            runCurrent()
            assertEquals(ChatPhase.Responding, transport.session.state.value.chat.phase)
            assertTrue(transport.session.steer("Another instruction"))
        } finally { transport.session.close() }
    }

    @Test fun rejectedSteeringRecoversItsDraftWithoutReplacingTheActiveTurn() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            assertTrue(transport.session.send("Original instruction"))
            runCurrent()
            val original = transport.commands().single { it.type == "prompt" }
            transport.events.send(appJson.encodeToString(SessionEvent(id = original.id, type = "response", command = "prompt", success = true)))
            transport.busy()
            runCurrent()
            assertTrue(transport.session.steer("Recover this instruction"))
            runCurrent()
            val steering = transport.commands().single { it.type == "steer" }
            transport.events.send(appJson.encodeToString(SessionEvent(id = steering.id, type = "response", command = "steer", success = false, error = "Steering rejected")))
            runCurrent()
            val rejected = transport.session.state.value.chat
            assertEquals("Recover this instruction", rejected.rejectedPrompt?.text)
            assertEquals("Steering rejected", rejected.error)
            assertEquals(ChatPhase.Responding, rejected.phase)
            assertTrue(rejected.agentBusy)
            assertEquals(listOf("Original instruction"), rejected.messages.map { it.text })
            transport.events.send(appJson.encodeToString(SessionEvent(type = "snapshot", data = SessionResponseData(
                thinkingLevel = "off", activity = "idle", activityMessage = "", messages = listOf(
                    SessionMessage("user", listOf(SessionContent("text", text = "Original instruction")), id = "original-user"),
                    SessionMessage("assistant", listOf(SessionContent("text", text = "Original answer")), id = "original-answer"))))))
            runCurrent()
            assertEquals(ChatPhase.Ready, transport.session.state.value.chat.phase)
            assertEquals(listOf("Original instruction", "Original answer"), transport.session.state.value.chat.messages.map { it.text })
            assertTrue(transport.session.send("The next turn"))
        } finally { transport.session.close() }
    }

    @Test fun pendingSteeringSurvivesWriteFailureSessionFailureAndClose() = runTest {
        for (failure in listOf("write", "fatal", "close")) {
            val transport = Commands(testScheduler)
            try {
                runCurrent()
                transport.ready()
                transport.busy()
                runCurrent()
                transport.failWrites = failure == "write"
                assertTrue(transport.session.steer("Keep this steering draft"))
                when (failure) {
                    "fatal" -> transport.events.send(appJson.encodeToString(SessionEvent(type = "fatal", error = "Agent stopped")))
                    "close" -> transport.session.close()
                }
                runCurrent()
                assertEquals("Keep this steering draft", transport.session.state.value.chat.rejectedPrompt?.text)
                assertFalse(transport.session.steer("After failure"))
                if (failure != "close") assertEquals(ChatPhase.Failed, transport.session.state.value.chat.phase)
            } finally { transport.session.close() }
        }
    }

    @Test fun aFailedPromptWriteRestoresThePromptForRetry() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            assertEquals(ChatPhase.Ready, transport.session.state.value.chat.phase)
            transport.failWrites = true
            assertTrue(transport.session.send("Please retry me"))
            runCurrent()
            val failed = transport.session.state.value.chat
            assertEquals(ChatPhase.Failed, failed.phase)
            assertEquals("Please retry me", failed.rejectedPrompt?.text)
            assertTrue(failed.messages.isEmpty())
            assertFalse(transport.session.send("Do not send after failure"))
            transport.session.loadOlder()
            runCurrent()
            assertFalse(transport.session.state.value.chat.loadingHistory)
            assertTrue(transport.commands().none { it.type == "load_history" })
        } finally { transport.session.close() }
    }

    @Test fun aFailedHistoryWriteKeepsTheSessionReadyForRetry() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            transport.failWrites = true
            transport.session.loadOlder()
            runCurrent()
            assertEquals(ChatPhase.Ready, transport.session.state.value.chat.phase)
            assertFalse(transport.session.state.value.chat.loadingHistory)
            assertEquals("Pipe is closed", transport.session.state.value.chat.historyError)
            transport.failWrites = false
            transport.session.loadOlder()
            runCurrent()
            assertTrue(transport.session.state.value.chat.loadingHistory)
            assertEquals("older-page", transport.commands().last().before)
        } finally { transport.session.close() }
    }

    @Test fun startupTimeoutFailsWithoutAResponse() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            advanceTimeBy(60_001)
            runCurrent()
            assertEquals(ChatPhase.Failed, transport.session.state.value.chat.phase)
            assertEquals("Could not start the session.", transport.session.state.value.chat.error)
        } finally { transport.session.close() }
    }

    @Test fun fatalEventsFailAReadySession() = runTest {
        for (message in listOf("Agent crashed", null)) {
            val transport = Commands(testScheduler)
            try {
                runCurrent()
                transport.ready()
                runCurrent()
                transport.events.send(appJson.encodeToString(SessionEvent(type = "fatal", error = message)))
                runCurrent()
                assertEquals(message ?: "The agent session stopped.", transport.session.state.value.chat.error)
                assertEquals(ChatPhase.Failed, transport.session.state.value.chat.phase)
            } finally { transport.session.close() }
        }
    }

    @Test fun anImageOnlyPromptIsSentWithoutInventingText() = runTest {
        val transport = Commands(testScheduler)
        try {
            assertFalse(transport.session.send("Wait for startup"))
            runCurrent()
            transport.ready()
            runCurrent()
            assertFalse(transport.session.send(" "))
            val image = ChatImage("/workspace/photo.png", "image/png")
            assertTrue(transport.session.send("", listOf(image)))
            runCurrent()
            val command = transport.commands().single { it.type == "prompt" }
            assertEquals("", command.message)
            assertEquals(image.path, command.images.single().path)
            assertEquals(image.mimeType, command.images.single().mimeType)
            assertEquals(listOf(ChatContent.Image(image)), transport.session.state.value.chat.messages.single().content)
        } finally { transport.session.close() }
    }

    @Test fun historyLoadsWaitForStartupAndDoNotDuplicateAnActiveOrExhaustedPage() = runTest {
        val transport = Commands(testScheduler)
        val history = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "",
            messages = listOf(SessionMessage("user", listOf(SessionContent("text", text = "Saved turn")), id = "saved-user")),
            historyCursor = "older-page", hasOlderMessages = true)
        try {
            runCurrent()
            transport.events.send(appJson.encodeToString(SessionEvent(type = "snapshot", data = history)))
            runCurrent()
            assertEquals(ChatPhase.Starting, transport.session.state.value.chat.phase)
            transport.session.loadOlder()
            runCurrent()
            assertTrue(transport.commands().none { it.type == "load_history" })
            val startup = transport.commands().first { it.type == "get_messages" }
            transport.events.send(appJson.encodeToString(SessionEvent(id = startup.id, type = "response",
                command = "get_messages", success = true, data = history)))
            runCurrent()
            repeat(2) { transport.session.loadOlder() }
            runCurrent()
            val loading = transport.commands().single { it.type == "load_history" }
            assertEquals("older-page", loading.before)
            assertTrue(transport.session.state.value.chat.loadingHistory)
            transport.events.send(appJson.encodeToString(SessionEvent(id = loading.id, type = "response",
                command = "load_history", success = true, data = history.copy(historyCursor = null, hasOlderMessages = false))))
            runCurrent()
            transport.session.loadOlder()
            runCurrent()
            assertEquals(1, transport.commands().count { it.type == "load_history" })
            assertFalse(transport.session.state.value.chat.loadingHistory)
            assertFalse(transport.session.state.value.chat.hasOlderMessages)
        } finally { transport.session.close() }
    }

    @Test fun closingDuringPromptWriteDoesNotPublishATransportFailure() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            transport.closeOnWrite = true
            assertTrue(transport.session.send("Work interrupted by close"))
            val beforeClose = transport.session.state.value.chat
            runCurrent()
            assertEquals(beforeClose, transport.session.state.value.chat)
            assertFalse(transport.session.send("After close"))
        } finally { transport.session.close() }
    }

    @Test fun closingDuringHistoryWriteDoesNotPublishAHistoryFailure() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            transport.closeOnWrite = true
            transport.session.loadOlder()
            val beforeClose = transport.session.state.value.chat
            runCurrent()
            assertEquals(beforeClose, transport.session.state.value.chat)
            assertFalse(transport.session.send("After close"))
        } finally { transport.session.close() }
    }

    @Test fun rejectedStartupResponsesPreserveTheAgentErrorOrExplainTheFailure() = runTest {
        for (message in listOf("Conversation history is unavailable", null)) {
            val transport = Commands(testScheduler)
            try {
                runCurrent()
                val request = transport.commands().first { it.type == "get_messages" }
                transport.events.send(appJson.encodeToString(SessionEvent(id = request.id, type = "response",
                    command = request.type, success = false, error = message)))
                runCurrent()
                assertEquals(ChatPhase.Failed, transport.session.state.value.chat.phase)
                assertEquals(message ?: "Could not connect to the session.", transport.session.state.value.chat.error)
                assertFalse(transport.session.send("Do not send after startup was rejected"))
            } finally { transport.session.close() }
        }
    }

    @Test fun anAlreadyActiveConversationCannotAcceptAnotherPromptDuringStartup() = runTest {
        for (data in listOf(SessionResponseData(isStreaming = true), SessionResponseData(isBusy = true))) {
            val transport = Commands(testScheduler)
            try {
                runCurrent()
                val request = transport.commands().first { it.type == "get_messages" }
                transport.events.send(appJson.encodeToString(SessionEvent(id = request.id, type = "response",
                    command = request.type, success = true, data = data.copy(thinkingLevel = "off", activity = "working", activityMessage = ""))))
                runCurrent()
                assertEquals(ChatPhase.Responding, transport.session.state.value.chat.phase)
                assertFalse(transport.session.send("Wait for the active conversation"))
                assertTrue(transport.commands().none { it.type == "prompt" })
            } finally { transport.session.close() }
        }
    }

    @Test fun historyWithoutAPageCursorDoesNotSendAnIncompleteRequest() = runTest {
        val transport = Commands(testScheduler)
        try {
            runCurrent()
            val request = transport.commands().first { it.type == "get_messages" }
            transport.events.send(appJson.encodeToString(SessionEvent(id = request.id, type = "response",
                command = request.type, success = true, data = SessionResponseData(thinkingLevel = "off", activity = "idle",
                    activityMessage = "", hasOlderMessages = true))))
            runCurrent()
            transport.session.loadOlder()
            runCurrent()
            assertEquals(ChatPhase.Ready, transport.session.state.value.chat.phase)
            assertFalse(transport.session.state.value.chat.loadingHistory)
            assertTrue(transport.commands().none { it.type == "load_history" })
        } finally { transport.session.close() }
    }

    private class Commands(scheduler: TestCoroutineScheduler) {
        val events = Channel<String>(Channel.UNLIMITED)
        private val sent = ByteArrayOutputStream()
        var failWrites = false
        var closeOnWrite = false
        private val output = mockk<OutputStream> {
                every { write(any<Int>()) } answers {
                    val value = firstArg<Int>()
                    if (closeOnWrite) { session.close(); throw IOException("Closed during write") }
                if (failWrites) throw IOException("Pipe is closed")
                sent.write(value)
                }
                every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { (self as OutputStream).write(it.toInt()) } }
                every { write(any<ByteArray>(), any(), any()) } answers {
                    val bytes = firstArg<ByteArray>()
                    val offset = secondArg<Int>()
                    repeat(thirdArg<Int>()) { (self as OutputStream).write(bytes[offset + it].toInt()) }
                }
                every { flush() } returns Unit
                every { close() } answers { Unit }
            }
        private val dispatcher = StandardTestDispatcher(scheduler)
        val session: ConversationSession = conversationSession(deviceControl = DeviceTestOwners(dispatcher).deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
val it = arg<String>(2)
Result.Success(run {
                val commandOutput = output
                var resourceClosed = false
                every { events(any()) } returns flow { for (event in events) emit(appJson.parseToJsonElement(event).jsonObject) }
                every { send(any(), any()) } answers {
                    val command = secondArg<JsonObject>()
                    captureResult({ it.message ?: "Could not write to the session." }) {
                        commandOutput.write((command.toString() + "\n").toByteArray())
                        commandOutput.flush()
                    }
                }
                every { close(any()) } answers {
                    if (!resourceClosed) {
                        resourceClosed = true
                        captureResult("Could not close the session.") {  events.close()  }
                    }
                    Unit
                }
                coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                AgentWorkerId("worker")
            })

            }
        })

        fun commands() = sent.toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
            .map { appJson.decodeFromString<SessionCommand>(it) }.toList()

        suspend fun ready() {
            val id = commands().first { it.type == "get_messages" }.id
            events.send(appJson.encodeToString(SessionEvent(id = id, type = "response", command = "get_messages", success = true,
                data = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "", historyCursor = "older-page", hasOlderMessages = true))))
        }

        suspend fun busy() {
            events.send(appJson.encodeToString(SessionEvent(type = "snapshot", data = SessionResponseData(
                thinkingLevel = "off", activity = "working", activityMessage = "Working", isStreaming = true, isBusy = true,
                messages = listOf(SessionMessage("user", listOf(SessionContent("text", text = "Original instruction")), id = "original-user"))))))
        }
    }
}
