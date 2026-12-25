package com.zoffl.android.bot.chat

import android.app.Application
import com.zoffl.android.bot.fixtures.conversationSession
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.map
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.stateful.chat.data

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationSessionTransitionsTest {
    @Test fun directCommandsPreserveRapidCommandOrder() = runTest {
        val transport = Transport(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.send(ChatPrompt("Run a command", emptyList())).assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            verify(exactly = 1) { transport.device.resume("owner", any()) }
            runCurrent()
            assertEquals(listOf("prompt", "abort"), transport.commands().map { it.getValue("type").jsonPrimitive.content })
            verify(exactly = 1) { transport.device.resume("owner", any()) }
            transport.session.retire().assertSuccess()
            runCurrent()
            stopping.await().assertFailure()
            coVerify(exactly = 1) { transport.device.unregister("owner") }
        } finally { transport.session.retire(); runCurrent() }
    }

    @Test fun stopWaitsForDeviceCleanupAndCloseDefeatsItsLateCompletion() = runTest {
        val transport = Transport(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.send(ChatPrompt("Run a command", emptyList())).assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.stop() }
            runCurrent()
            val request = transport.commands().last()
            transport.ready()
            transport.events.send(Result.Success(buildJsonObject {
                put("id", request.getValue("id").jsonPrimitive.content)
                put("type", "response")
                put("command", "abort")
                put("success", true)
            }))
            runCurrent()
            assertFalse(stopping.isCompleted)
            assertEquals(ChatPhase.Finishing, chatPhaseOf(transport.session.state.value.chat))
            transport.session.send(ChatPrompt("Wait for cleanup", emptyList())).assertFailure()
            val retiring = async { transport.session.retire() }
            runCurrent()
            stopping.await().assertFailure()
            val closedChat = transport.session.state.value.chat
            transport.cleanup.complete(Unit)
            retiring.await().assertSuccess()
            assertEquals(closedChat, transport.session.state.value.chat)
            coVerify(exactly = 1) { transport.device.finish("owner") }
            coVerify(exactly = 1) { transport.device.unregister("owner") }
        } finally {
            transport.cleanup.complete(Unit)
            transport.session.retire()
        }
    }

    @Test fun bufferedNativeRepliesCannotReplaceTheFirstFailure() = runTest {
        val transport = Transport(testScheduler)
        try {
            transport.session.open().assertSuccess()
            runCurrent()
            transport.ready()
            runCurrent()
            transport.events.send(Result.Failure("Original failure"))
            transport.ready()
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(transport.session.state.value.chat))
            assertEquals(UiText.Literal("Original failure"), transport.session.state.value.chat.data.error)
            coVerify(exactly = 1) { transport.device.unregister("owner") }
        } finally {
            transport.cleanup.complete(Unit)
            transport.session.retire()
        }
    }

    private class Transport(scheduler: TestCoroutineScheduler) {
        val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
        val cleanup = CompletableDeferred<Unit>()
        private val idle = buildJsonObject {
            put("type", "snapshot")
            putJsonObject("data") {
                put("messages", JsonArray(emptyList()))
                put("historyCursor", JsonNull)
                put("hasOlderMessages", false)
                put("isStreaming", false)
                put("isBusy", false)
                put("thinkingLevel", "off")
                put("activity", "idle")
                put("activityMessage", "")
            }
        }
        private val sent = mutableListOf<JsonObject>()
        private val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val device = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returns "owner"
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } coAnswers { cleanup.await() }
            coEvery { unregister(any()) } returns Unit
        }
        private val worker = HostSessionKey(1L)
        private val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(worker)
            every { events(worker) } returns events.receiveAsFlow().map { it.map(::hostEventEnvelope) }
            every { send(worker, any()) } answers {
                sent.add(secondArg<HostCommand<*>>().toJsonObject())
                Result.Success(Unit)
            }
            every { closeSession(worker) } answers { events.close(); Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val session = conversationSession(deviceControl = device, host = host,
            ioDispatcher = StandardTestDispatcher(scheduler))

        fun commands() = sent.toList()

        suspend fun ready() = events.send(Result.Success(idle))
    }
}
