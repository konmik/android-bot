package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.fixtures.conversationSession
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.chatMessageText
import com.zoffl.mybot.gateway.runtime.hostEventEnvelope
import com.zoffl.mybot.gateway.runtime.toJsonObject
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.chatPhaseOf
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.mybot.stateful.chat.data

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationCommandsTest {
    private suspend fun ProjectSession.sendText(text: String, images: List<ChatImage> = emptyList()) =
        send(ChatPrompt(text, images))

    private suspend fun ProjectSession.steerText(text: String, images: List<ChatImage> = emptyList()) =
        steer(ChatPrompt(text, images))

    @Test fun stopFollowsThePromptAndUsesTheIdleSnapshotEvenBeforeNativeAcceptance() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText("Original instruction").assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            assertTrue((transport.session.state.value.chat as? ChatState.Responding)?.stopping == true)
            transport.session.sendText("A conflicting prompt").assertFailure()
            transport.session.steerText("A conflicting steer").assertFailure()
            transport.session.stop().assertFailure()
            runCurrent()
            assertEquals(listOf("prompt", "abort"), transport.commands().takeLast(2).map { it.string("type") })
            val stop = transport.commands().last()
            transport.publish(transport.snapshot(messages = listOf(
                transport.textMessage("user", "Original instruction", "native-user"),
            )))
            runCurrent()
            assertFalse(stopping.isCompleted)
            transport.acknowledge(stop)
            runCurrent()
            stopping.await().assertSuccess()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertTrue(transport.session.state.value.chat is ChatState.Ready)
            assertEquals(listOf("Original instruction"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.session.sendText("Continue in the same conversation").assertSuccess()
        } finally { transport.session.retire() }
    }

    @Test fun clearWaitsForItsMatchingReplyAndClearsOnlyAuthoritativeHistory() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.busy()
            runCurrent()
            transport.session.clear().assertFailure()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            val stop = transport.commands().last()
            val saved = transport.textMessage("user", "Saved message", "saved")
            transport.publish(transport.snapshot(messages = listOf(saved)))
            transport.acknowledge(stop)
            runCurrent()
            stopping.await().assertSuccess()
            val clearing = async(start = CoroutineStart.UNDISPATCHED) { transport.session.clear() }
            assertEquals(listOf("Saved message"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.session.sendText("A conflicting prompt").assertFailure()
            runCurrent()
            val clear = transport.commands().last()
            transport.acknowledge("another-request", clear.string("type"))
            runCurrent()
            assertFalse(clearing.isCompleted)
            assertEquals(listOf("Saved message"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.publish(transport.snapshot())
            runCurrent()
            assertFalse(clearing.isCompleted)
            assertTrue(transport.session.state.value.chat.data.messages.isEmpty())
            transport.acknowledge(clear)
            runCurrent()
            clearing.await().assertSuccess()
            assertTrue(transport.session.state.value.chat.data.messages.isEmpty())
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertFalse(transport.session.state.value.chat.data.hasOlderMessages)
            transport.session.sendText("A fresh context in the same session").assertSuccess()
        } finally { transport.session.retire() }
    }

    @Test fun failedControlsPreserveHistoryAndReleaseAdmission() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            transport.busy()
            runCurrent()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            val command = transport.commands().last()
            transport.events.send(Result.Success(transport.response(command.string("id"), "abort", false, "Stop rejected")))
            runCurrent()
            stopping.await().assertFailure()
            assertEquals(ChatPhase.Responding, chatPhaseOf(transport.session.state.value.chat))
            assertEquals(listOf("Original instruction"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            assertFalse((transport.session.state.value.chat as ChatState.Responding).stopping)
            assertEquals("Stop rejected", transport.session.state.value.chat.data.error)
        } finally { transport.session.retire() }
    }

    @Test fun stoppingPreservesAPromptRejectedBeforeTheAbortReply() = runTest {
        val transport = Commands(testScheduler)
        val rejected = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.session.rejectedPrompts.collect(rejected::add) }
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText("Recover this prompt").assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            val prompt = transport.commands().single { it.string("type") == "prompt" }
            val stop = transport.commands().single { it.string("type") == "abort" }
            transport.events.send(Result.Success(transport.response(prompt.string("id"), "prompt", false, "Prompt rejected")))
            transport.publish(transport.snapshot())
            transport.acknowledge(stop)
            runCurrent()
            stopping.await().assertSuccess()
            assertEquals("Recover this prompt", rejected.lastOrNull()?.text)
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
        } finally { collector.cancel(); transport.session.retire() }
    }

    @Test fun cancellingAControlWaiterDoesNotCancelItsSessionOwnedTimeout() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            transport.busy()
            runCurrent()
            val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            stopping.cancelAndJoin()
            advanceTimeBy(60_001)
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            assertTrue(transport.session.state.value.chat is ChatState.Failed)
            assertEquals("The chat control request timed out.", transport.session.state.value.chat.data.error)
        } finally { transport.session.retire() }
    }

    @Test fun steeringRequiresNativeBusyStateAndTracksAcknowledgementsById() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            transport.session.steerText("Wait for startup").assertFailure()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.steerText("Not busy").assertFailure()
            transport.session.sendText("Original instruction").assertSuccess()
            transport.session.steerText("Wait for the native run").assertFailure()
            runCurrent()
            val original = transport.commands().single { it.string("type") == "prompt" }
            transport.events.send(Result.Success(transport.response(original.string("id"), "prompt", true)))
            transport.busy()
            runCurrent()
            transport.session.steerText(" ").assertFailure()
            val image = ChatImage("/workspace/photo.png", "image/png")
            val before = transport.session.state.value.chat.data.messages
            transport.session.steerText("  Follow this instead  ", listOf(image)).assertSuccess()
            transport.session.steerText("Do not overwrite pending steering").assertFailure()
            runCurrent()
            val steering = transport.commands().single { it.string("type") == "steer" }
            assertEquals("  Follow this instead  ", steering.string("message"))
            assertEquals(image.path, steering["images"]!!.jsonArray.single().jsonObject.string("path"))
            assertEquals(image.mimeType, steering["images"]!!.jsonArray.single().jsonObject.string("mimeType"))
            assertEquals(before, transport.session.state.value.chat.data.messages)
            transport.events.send(Result.Success(transport.response("unrelated", "steer", true)))
            runCurrent()
            transport.session.steerText("Still awaiting acknowledgement").assertFailure()
            transport.events.send(Result.Success(transport.response(steering.string("id"), "steer", true)))
            runCurrent()
            assertEquals(ChatPhase.Responding, chatPhaseOf(transport.session.state.value.chat))
            transport.session.steerText("Another instruction").assertSuccess()
        } finally { transport.session.retire() }
    }

    @Test fun rejectedSteeringRecoversItsDraftWithoutReplacingTheActiveTurn() = runTest {
        val transport = Commands(testScheduler)
        val rejectedPrompts = mutableListOf<ChatPrompt>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.session.rejectedPrompts.collect(rejectedPrompts::add) }
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText("Original instruction").assertSuccess()
            runCurrent()
            val original = transport.commands().single { it.string("type") == "prompt" }
            transport.events.send(Result.Success(transport.response(original.string("id"), "prompt", true)))
            transport.busy()
            runCurrent()
            transport.session.steerText("Recover this instruction").assertSuccess()
            runCurrent()
            val steering = transport.commands().single { it.string("type") == "steer" }
            transport.events.send(Result.Success(transport.response(steering.string("id"), "steer", false, "Steering rejected")))
            runCurrent()
            val rejected = transport.session.state.value.chat
            assertEquals("Recover this instruction", rejectedPrompts.lastOrNull()?.text)
            assertEquals("Steering rejected", rejected.data.error)
            assertEquals(ChatPhase.Responding, chatPhaseOf(rejected))
            assertTrue(rejected.data.agentBusy)
            assertEquals(listOf("Original instruction"), rejected.data.messages.map(::chatMessageText))
            transport.publish(transport.snapshot(messages = listOf(
                transport.textMessage("user", "Original instruction", "original-user"),
                transport.textMessage("assistant", "Original answer", "original-answer"),
            )))
            runCurrent()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertEquals(listOf("Original instruction", "Original answer"), transport.session.state.value.chat.data.messages.map(::chatMessageText))
            transport.session.sendText("The next turn").assertSuccess()
        } finally { collector.cancel(); transport.session.retire() }
    }

    @Test fun pendingSteeringSurvivesWriteFailureSessionFailureAndClose() = runTest {
        for (failure in listOf("write", "fatal", "close")) {
            val transport = Commands(testScheduler)
            val rejected = mutableListOf<ChatPrompt>()
            val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.session.rejectedPrompts.collect(rejected::add) }
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.ready()
                transport.busy()
                runCurrent()
                transport.failDelivery = failure == "write"
                transport.session.steerText("Keep this steering draft").assertSuccess()
                when (failure) {
                    "fatal" -> transport.events.send(Result.Failure("Agent stopped"))
                    "close" -> transport.session.unload().assertSuccess()
                }
                runCurrent()
                assertEquals("Keep this steering draft", rejected.lastOrNull()?.text)
                transport.session.steerText("After failure").assertFailure()
                if (failure != "close") assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            } finally { collector.cancel(); transport.session.retire() }
        }
    }

    @Test fun aFailedPromptWriteRestoresThePromptForRetry() = runTest {
        val transport = Commands(testScheduler)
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
        val transport = Commands(testScheduler)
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
            assertEquals("Pipe is closed", transport.session.state.value.chat.data.historyError)
            transport.rejectCommands = false
            transport.session.loadOlder().assertSuccess()
            runCurrent()
            assertTrue(transport.session.state.value.chat.data.loadingHistory)
            assertEquals("older-page", transport.commands().last().string("before"))
        } finally { transport.session.retire() }
    }

    @Test fun startupTimeoutFailsWithoutAFirstSnapshot() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            advanceTimeBy(60_001)
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            assertEquals("Could not start the session.", transport.session.state.value.chat.data.error)
        } finally { transport.session.retire() }
    }

    @Test fun fatalEventsFailAReadySession() = runTest {
        for (message in listOf("Agent crashed", null)) {
            val transport = Commands(testScheduler)
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.ready()
                runCurrent()
                transport.events.send(Result.Failure(message ?: "The agent session stopped."))
                runCurrent()
                assertEquals(message ?: "The agent session stopped.", transport.session.state.value.chat.data.error)
                assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            } finally { transport.session.retire() }
        }
    }

    @Test fun anImageOnlyPromptIsSentWithoutInventingText() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.sendText(" ").assertFailure()
            val image = ChatImage("/workspace/photo.png", "image/png")
            transport.session.sendText("", listOf(image)).assertSuccess()
            runCurrent()
            val command = transport.commands().single { it.string("type") == "prompt" }
            assertEquals("", command.string("message"))
            assertEquals(image.path, command["images"]!!.jsonArray.single().jsonObject.string("path"))
            assertEquals(image.mimeType, command["images"]!!.jsonArray.single().jsonObject.string("mimeType"))
            assertEquals(listOf(ChatContent.Image(image)), transport.session.state.value.chat.data.messages.single().content)
        } finally { transport.session.retire() }
    }

    @Test fun historyLoadsWaitForStartupAndDoNotDuplicateAnActiveOrExhaustedPage() = runTest {
        val transport = Commands(testScheduler)
        val savedTurn = listOf(transport.textMessage("user", "Saved turn", "saved-user"))
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            assertEquals(ChatPhase.Starting, chatPhaseOf(transport.session.state.value.chat))
            val loadingWhileStarting = async(start = CoroutineStart.UNDISPATCHED) { transport.session.loadOlder() }
            runCurrent()
            assertTrue(transport.commands().none { it.string("type") == "load_history" })
            transport.publish(transport.snapshot(messages = savedTurn, historyCursor = "older-page", hasOlderMessages = true))
            loadingWhileStarting.await().assertSuccess()
            transport.session.loadOlder().assertFailure()
            runCurrent()
            val loading = transport.commands().single { it.string("type") == "load_history" }
            assertEquals("older-page", loading.string("before"))
            assertTrue(transport.session.state.value.chat.data.loadingHistory)
            transport.publish(transport.snapshot(messages = savedTurn, historyCursor = null, hasOlderMessages = false))
            runCurrent()
            assertTrue(transport.session.state.value.chat.data.loadingHistory)
            transport.acknowledge(loading)
            runCurrent()
            transport.session.loadOlder().assertSuccess()
            runCurrent()
            assertEquals(1, transport.commands().count { it.string("type") == "load_history" })
            assertFalse(transport.session.state.value.chat.data.loadingHistory)
            assertFalse(transport.session.state.value.chat.data.hasOlderMessages)
        } finally { transport.session.retire() }
    }

    @Test fun fatalStartupEventsPreserveTheAgentErrorOrExplainTheFailure() = runTest {
        for (message in listOf("Conversation history is unavailable", null)) {
            val transport = Commands(testScheduler)
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.events.send(Result.Success(buildJsonObject {
                    put("type", "fatal")
                    if (message != null) put("error", message)
                }))
                runCurrent()
                assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
                assertEquals(message ?: "The agent session stopped.", transport.session.state.value.chat.data.error)
            } finally { transport.session.retire() }
        }
    }

    @Test fun anAlreadyActiveConversationCannotAcceptAnotherPromptDuringStartup() = runTest {
        for ((streaming, busy) in listOf(true to false, false to true)) {
            val transport = Commands(testScheduler)
            try {
                transport.session.open().assertSuccess()
                runCurrent()
                transport.publish(transport.snapshot(isStreaming = streaming, isBusy = busy, activity = "working"))
                runCurrent()
                assertEquals(ChatPhase.Responding, chatPhaseOf(transport.session.state.value.chat))
                transport.session.sendText("Wait for the active conversation").assertFailure()
                assertTrue(transport.commands().none { it.string("type") == "prompt" })
            } finally { transport.session.retire() }
        }
    }

    @Test fun historyWithoutAPageCursorDoesNotSendAnIncompleteRequest() = runTest {
        val transport = Commands(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.publish(transport.snapshot(hasOlderMessages = true))
            runCurrent()
            transport.session.loadOlder().assertSuccess()
            runCurrent()
            assertEquals(ChatPhase.Ready, chatPhaseOf(transport.session.state.value.chat))
            assertFalse(transport.session.state.value.chat.data.loadingHistory)
            assertTrue(transport.commands().none { it.string("type") == "load_history" })
        } finally { transport.session.retire() }
    }

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content

    private class Commands(scheduler: TestCoroutineScheduler) {
        val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
        private val sent = mutableListOf<JsonObject>()
        var failDelivery = false
        var rejectCommands = false
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private var owner = ""
        private val worker = HostSessionKey(1L)
        private val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                Result.Success(worker)
            }
            every { events(worker) } returns events.receiveAsFlow().map { it.map(::hostEventEnvelope) }
            every { send(worker, any()) } answers {
                if (rejectCommands) Result.Failure("Pipe is closed")
                else {
                    sent.add(secondArg<HostCommand<*>>().toJsonObject())
                    if (failDelivery) {
                        events.trySend(Result.Failure("Pipe is closed"))
                    }
                    Result.Success(Unit)
                }
            }
            every { closeSession(worker) } answers { events.close(); Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val session: ProjectSession = conversationSession(deviceControl = device, ioDispatcher = dispatcher, host = host)

        fun commands() = sent.toList()

        fun textMessage(role: String, text: String, id: String) = buildJsonObject {
            put("role", role)
            put("id", id)
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
        }

        fun snapshot(
            messages: List<JsonObject> = emptyList(),
            historyCursor: String? = null,
            hasOlderMessages: Boolean = false,
            isStreaming: Boolean = false,
            isBusy: Boolean = false,
            activity: String = "idle",
            activityMessage: String = "",
        ) = buildJsonObject {
            put("type", "snapshot")
            putJsonObject("data") {
                put("messages", JsonArray(messages))
                if (historyCursor == null) put("historyCursor", JsonNull) else put("historyCursor", historyCursor)
                put("hasOlderMessages", hasOlderMessages)
                put("isStreaming", isStreaming)
                put("isBusy", isBusy)
                put("thinkingLevel", "off")
                put("activity", activity)
                put("activityMessage", activityMessage)
            }
        }

        fun response(id: String, command: String, success: Boolean, error: String? = null) = buildJsonObject {
            put("id", id)
            put("type", "response")
            put("command", command)
            put("success", success)
            if (error != null) put("error", error)
        }

        suspend fun publish(event: JsonObject) = events.send(Result.Success(event))

        suspend fun acknowledge(command: JsonObject) =
            acknowledge(command.getValue("id").jsonPrimitive.content, command.getValue("type").jsonPrimitive.content)

        suspend fun acknowledge(id: String, command: String) =
            events.send(Result.Success(response(id, command, true)))

        suspend fun ready() = publish(snapshot(historyCursor = "older-page", hasOlderMessages = true))

        suspend fun busy() = publish(snapshot(
            messages = listOf(textMessage("user", "Original instruction", "original-user")),
            isStreaming = true,
            isBusy = true,
            activity = "working",
            activityMessage = "Working",
        ))
    }
}
