package com.zoffl.android.bot.chat

import android.app.Application
import com.zoffl.android.bot.fixtures.conversationSession
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.map
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.stateful.chat.data

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationStateVerificationTest {
    @Test fun commandAdmissionPrecedesSubmittedStatePublication() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.onSend = {
                assertEquals(ChatPhase.Ready, chatPhaseOf(fixture.session.state.value.chat))
                assertTrue(fixture.session.state.value.chat.data.messages.isEmpty())
                Result.Success(Unit)
            }
            fixture.session.send(ChatPrompt("Publish after admission", emptyList())).assertSuccess()
            val submitted = fixture.session.state.value
            assertEquals(ChatPhase.Responding, chatPhaseOf(submitted.chat))
            assertEquals("Publish after admission", chatMessageText(submitted.chat.data.messages.single()))
            verify(exactly = 1) { fixture.device.resume("owner", any()) }
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun failedAdmissionDoesNotPublishSubmittedState() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.onSend = {
                assertEquals(ChatPhase.Ready, chatPhaseOf(fixture.session.state.value.chat))
                Result.Failure("The session rejected admission.")
            }
            fixture.session.send(ChatPrompt("Keep this draft", emptyList())).assertFailure()
            val failed = fixture.session.state.value
            assertEquals(ChatPhase.Failed, chatPhaseOf(failed.chat))
            assertEquals(UiText.Literal("The session rejected admission."), failed.chat.data.error)
            assertTrue(failed.chat.data.messages.isEmpty())
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun clearReturnsAfterPublishingEmptyHistory() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.emit(fixture.snapshot(messages = listOf(fixture.textMessage("user", "Keep until clear", "saved"))))
            assertEquals("Keep until clear", chatMessageText(fixture.session.state.value.chat.data.messages.single()))
            fixture.replyToClear = true
            withContext(fixture.dispatcher) {
                fixture.session.clear().assertSuccess()
                assertTrue(fixture.session.state.value.chat.data.messages.isEmpty())
            }
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun deviceAccessUsesTheSameInitialAndObservedProjection() = runTest {
        val fixture = Fixture(testScheduler, requiresAccess = true)
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            assertTrue(fixture.session.state.value.chat.data.requiresDeviceControlAccess)
            fixture.deviceState.value = Readiness.Ready(DeviceControlState())
            runCurrent()
            assertFalse(fixture.session.state.value.chat.data.requiresDeviceControlAccess)
            fixture.deviceState.value = Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner")))
            runCurrent()
            assertTrue(fixture.session.state.value.chat.data.requiresDeviceControlAccess)
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun terminalFailureRejectsLaterNativeAndDependencyEvents() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.emit(fixture.fatal("First failure"))
            runCurrent()
            val failed = fixture.session.state.value
            assertEquals(ChatPhase.Failed, chatPhaseOf(failed.chat))
            assertEquals(UiText.Literal("First failure"), failed.chat.data.error)
            fixture.ready()
            fixture.emit(fixture.snapshot(isBusy = true, isStreaming = true, activity = "working"))
            fixture.emit(fixture.fatal("Later failure"))
            fixture.deviceState.value = Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner")))
            runCurrent()
            assertEquals(failed, fixture.session.state.value)
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun closedSessionRejectsLaterNativeEvents() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.session.open().assertSuccess()
        fixture.ready()
        fixture.session.retire().assertSuccess()
        runCurrent()
        val closed = fixture.session.state.value
        assertFalse(closed.loaded)
        fixture.emit(fixture.snapshot(isBusy = true, isStreaming = true, activity = "working"))
        fixture.ready()
        fixture.emit(fixture.fatal("After close"))
        assertEquals(closed, fixture.session.state.value)
        fixture.session.send(ChatPrompt("After close", emptyList())).assertFailure()
        verify(exactly = 0) { fixture.host.send(any(), any()) }
    }

    @Test fun closeDefeatsDelayedCleanupCompletion() = runTest {
        val fixture = Fixture(testScheduler)
        val cleanup = CompletableDeferred<Unit>()
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.emit(fixture.snapshot(isBusy = true, isStreaming = true, activity = "working"))
            coEvery { fixture.device.finish("owner") } coAnswers { cleanup.await() }
            val delivered = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                fixture.emit(fixture.snapshot())
            }
            runCurrent()
            assertEquals(ChatPhase.Finishing, chatPhaseOf(fixture.session.state.value.chat))
            fixture.session.send(ChatPrompt("Wait for device cleanup", emptyList())).assertFailure()
            val retiring = async { fixture.session.retire() }
            runCurrent()
            val closedChat = fixture.session.state.value.chat
            cleanup.complete(Unit)
            delivered.await()
            retiring.await().assertSuccess()
            assertEquals(closedChat, fixture.session.state.value.chat)
        } finally { cleanup.complete(Unit); fixture.session.retire(); runCurrent() }
    }

    private class Fixture(private val scheduler: TestCoroutineScheduler, requiresAccess: Boolean = false) {
        val dispatcher = StandardTestDispatcher(scheduler).limitedParallelism(1)
        val deviceState = MutableStateFlow<DeviceState>(
            if (requiresAccess) Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner")))
            else Readiness.Ready(DeviceControlState()),
        )
        private val received = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
        var onSend: (JsonObject) -> Result<Unit, String> = { Result.Success(Unit) }
        var replyToClear = false
        private val worker = HostSessionKey(1L)
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(worker)
            every { events(worker) } returns received.receiveAsFlow().map { it.map(::hostEventEnvelope) }
            every { send(worker, any()) } answers {
                val command = secondArg<HostCommand<*>>().toJsonObject()
                if (replyToClear && command.getValue("type").jsonPrimitive.content == "clear") {
                    check(received.trySend(Result.Success(snapshot())).isSuccess)
                    check(received.trySend(Result.Success(buildJsonObject {
                        put("id", command.getValue("id").jsonPrimitive.content)
                        put("type", "response")
                        put("command", "clear")
                        put("success", true)
                    })).isSuccess)
                    Result.Success(Unit)
                } else onSend(command)
            }
            every { closeSession(worker) } answers { received.close(); Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val device = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returns "owner"
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } returns Unit
            coEvery { unregister(any()) } returns Unit
        }
        val session = conversationSession(deviceControl = device, host = host, ioDispatcher = dispatcher)

        fun textMessage(role: String, text: String, id: String) = buildJsonObject {
            put("role", role)
            put("id", id)
            putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", text) }) }
        }

        fun snapshot(messages: List<JsonObject> = emptyList(), isBusy: Boolean = false, isStreaming: Boolean = false, activity: String = "idle") = buildJsonObject {
            put("type", "snapshot")
            putJsonObject("data") {
                put("messages", JsonArray(messages))
                put("historyCursor", JsonNull)
                put("hasOlderMessages", false)
                put("isStreaming", isStreaming)
                put("isBusy", isBusy)
                put("thinkingLevel", "off")
                put("activity", activity)
                put("activityMessage", "")
            }
        }

        fun fatal(error: String) = buildJsonObject { put("type", "fatal"); put("error", error) }

        suspend fun emit(event: JsonObject) {
            received.trySend(Result.Success(event))
            scheduler.runCurrent()
        }

        suspend fun ready() = emit(snapshot())
    }
}
