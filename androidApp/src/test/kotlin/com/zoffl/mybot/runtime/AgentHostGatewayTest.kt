package com.zoffl.mybot.runtime

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.settings.ProviderCommand
import com.zoffl.mybot.gateway.settings.ProviderEvent
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentHostGatewayTest {
    @Test
    fun routesConversationAndProviderCommandsToTheirOwnWorkers() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val retained = host.gateway.retain().assertSuccess()
        val chat = host.open("chat")
        val provider = host.open("provider", settings = true)
        runCurrent()
        host.gateway.open("chat", "/workspace", "duplicate").assertFailure()
        val command = SessionCommand(id = "history", type = "get_state")
        val cancel = ProviderCommand.CancelAuthentication("login")
        host.gateway.sendConversation(chat, command).assertSuccess()
        host.gateway.sendProvider(provider, cancel).assertSuccess()
        host.gateway.sendConversation(provider, command).assertFailure()
        host.gateway.sendProvider(chat, cancel).assertFailure()
        host.gateway.conversationEvents(provider).first().assertFailure()
        host.gateway.providerEvents(AgentWorkerId("unknown")).first().assertFailure()
        runCurrent()
        assertEquals(listOf("chat", "provider", "chat", "provider"), host.commands.map { it.getValue("sessionId").jsonPrimitive.content })

        host.event("unrelated", "fatal")
        host.event("chat", "ready")
        host.event("chat", "response") {
            put("id", command.id)
            put("command", command.type)
            put("success", true)
        }
        host.event("provider", "ignored")
        host.event("provider", "catalog")
        host.event("provider", "response") { put("id", "query"); put("success", false) }
        assertEquals(command.id, host.gateway.conversationEvents(chat).first().assertSuccess().id)
        host.gateway.providerEvents(provider).first().assertFailure()
        assertTrue(host.gateway.providerEvents(provider).first().assertSuccess() is ProviderEvent.Reply)

        host.gateway.close(chat)
        host.gateway.close(chat)
        host.gateway.sendConversation(chat, command).assertFailure()
        host.event("chat", "closed")
        host.event("provider", "closed")
        runCurrent()
        host.gateway.awaitClosed(chat).assertSuccess()
        host.gateway.awaitClosed(provider).assertSuccess()
        coVerify(exactly = 0) { host.processes.release(any()) }
        host.gateway.release(retained)
        host.gateway.release(retained)
        runCurrent()
        coVerify(exactly = 1) { host.processes.release(host.process) }
    }

    @Test
    fun aReplacementWaitsForDeviceCleanupAfterTheOldWorkerExits() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val retained = host.gateway.retain().assertSuccess()
        val first = host.open("chat")
        val cleanup = Job()
        every { host.device.unregister("chat") } returns cleanup
        host.gateway.close(first)
        val replacement = async { host.gateway.open("chat", "/workspace", "replacement") }
        runCurrent()
        host.event("chat", "closed")
        host.event("chat", "fatal")
        runCurrent()
        assertFalse(replacement.isCompleted)
        cleanup.complete()
        runCurrent()
        host.gateway.awaitClosed(first).assertSuccess()
        val second = replacement.await().assertSuccess()
        host.event("chat", "closed")
        runCurrent()
        host.gateway.awaitClosed(second).assertSuccess()
        verify(exactly = 1) { host.device.unregister("replacement") }
        host.gateway.release(retained)
        runCurrent()
    }

    @Test
    fun aBackedUpWriterRejectsCommandsAndNewWorkersWhileStillAllowingClose() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val writer = CompletableDeferred<Unit>()
        coEvery { host.processes.send(host.process, any(), false) } coAnswers {
            writer.await()
            host.recordCommand(secondArg())
        }
        val chat = host.open("chat")
        runCurrent()
        val command = SessionCommand(id = "request", type = "get_state")
        repeat(64) { host.gateway.sendConversation(chat, command).assertSuccess() }
        host.gateway.sendConversation(chat, command).assertFailure()
        host.gateway.open("second", "/workspace", "second").assertFailure()
        host.gateway.close(chat)
        writer.complete(Unit)
        runCurrent()
        assertEquals("close", host.commands.last().getValue("type").jsonPrimitive.content)
        val second = host.open("second")
        host.event("chat", "closed")
        host.event("second", "closed")
        runCurrent()
        host.gateway.awaitClosed(chat).assertSuccess()
        host.gateway.awaitClosed(second).assertSuccess()
    }

    @Test
    fun workerExitTimeoutStopsTheHostAndRetainsFailureForBothWorkers() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val chat = host.open("chat")
        val provider = host.open("provider", settings = true)
        host.diagnostics.send(Result.Success("worker exit timed out"))
        runCurrent()
        host.gateway.close(chat)
        advanceTimeBy(10_000)
        runCurrent()
        val failure = host.gateway.awaitClosed(chat).assertFailure()
        assertEquals(failure, host.gateway.awaitClosed(provider).assertFailure())
        assertEquals(failure, host.gateway.conversationEvents(chat).first().assertFailure())
        assertEquals(failure, host.gateway.providerEvents(provider).first().assertFailure())
        assertTrue(failure.contains("worker exit timed out"))
        coVerify(exactly = 1) { host.processes.release(host.process) }
    }

    @Test
    fun chatOverflowAndProviderFatalCloseOnlyTheirOwnWorker() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val chat = host.open("chat")
        val provider = host.open("provider", settings = true)
        repeat(65) { host.event("chat", "unconsumed") }
        runCurrent()
        val overflow = host.gateway.conversationEvents(chat).toList().last().assertFailure()
        assertTrue(overflow.isNotBlank())
        host.gateway.sendProvider(provider, ProviderCommand.CancelAuthentication("login")).assertSuccess()
        host.event("provider", "fatal")
        host.event("provider", "fatal") { put("error", "second failure") }
        host.event("provider", "ignored")
        runCurrent()
        val failure = host.gateway.providerEvents(provider).first().assertFailure()
        assertTrue(failure != "second failure")
        host.event("chat", "closed")
        host.event("provider", "closed")
        runCurrent()
        host.gateway.awaitClosed(chat).assertSuccess()
        host.gateway.awaitClosed(provider).assertSuccess()
    }

    @Test
    fun releaseFailureHoldsTheOldHostUntilItCanBeStopped() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val chat = host.open("chat")
        coEvery { host.processes.release(host.process) } returns Result.Failure("release failed")
        host.output.send(Result.Success("{invalid"))
        runCurrent()
        assertEquals("release failed", host.gateway.awaitClosed(chat).assertFailure())
        verify(exactly = 0) { host.device.unregister("chat") }

        coEvery { host.processes.release(host.process) } returns Result.Success(Unit)
        val replacement = async { host.gateway.open("replacement", "/workspace", "replacement") }
        runCurrent()
        val worker = replacement.await().assertSuccess()
        verify(exactly = 1) { host.device.unregister("chat") }
        host.event("replacement", "closed")
        runCurrent()
        host.gateway.awaitClosed(worker).assertSuccess()
    }

    @Test
    fun failedStartupUnblocksConcurrentOpenAndCanBeRetried() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val startup = CompletableDeferred<Unit>()
        coEvery { host.processes.openHost() } coAnswers {
            startup.await()
            throw IllegalStateException()
        }
        val first = async { host.gateway.open("chat", "/workspace", "chat") }
        val second = async { host.gateway.open("provider", "/workspace", "provider", settings = true) }
        runCurrent()
        startup.complete(Unit)
        runCurrent()
        assertEquals(first.await().assertFailure(), second.await().assertFailure())
        coVerify(exactly = 1) { host.processes.openHost() }
        host.gateway.awaitClosed(AgentWorkerId("unknown")).assertFailure()

        coEvery { host.processes.openHost() } returns Result.Success(host.process)
        val worker = host.open("chat")
        host.event("chat", "closed")
        runCurrent()
        host.gateway.awaitClosed(worker).assertSuccess()
    }

    @Test
    fun aRetainedHostRetriesStartupAfterTheOldProcessExits() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val token = host.gateway.retain().assertSuccess()
        val chat = host.open("chat")
        coEvery { host.processes.openHost() } returnsMany listOf(Result.Failure("startup blocked"), Result.Success(host.process))
        host.output.send(Result.Success(null))
        runCurrent()
        host.gateway.awaitClosed(chat).assertFailure()
        advanceTimeBy(1_000)
        runCurrent()
        coVerify(exactly = 2) { host.processes.openHost() }
        advanceTimeBy(2_000)
        runCurrent()
        coVerify(exactly = 3) { host.processes.openHost() }
        val replacement = host.open("chat")
        host.event("chat", "closed")
        runCurrent()
        host.gateway.awaitClosed(replacement).assertSuccess()
        host.gateway.release(token)
        runCurrent()
        coVerify(exactly = 2) { host.processes.release(host.process) }
    }

    @Test
    fun aPipeFailureEndsTheActiveWorkerAndReleasesItsDevice() = runTest {
        for (stream in listOf("command", "output", "diagnostics")) {
            val host = Host(StandardTestDispatcher(testScheduler))
            val chat = host.open("chat")
            runCurrent()
            val failure = "Failed to use the $stream pipe"
            when (stream) {
                "command" -> {
                    coEvery { host.processes.send(host.process, any(), false) } returns Result.Failure(failure)
                    host.gateway.sendConversation(chat, SessionCommand(id = "history", type = "get_state")).assertSuccess()
                }
                "output" -> host.output.send(Result.Failure(failure))
                else -> host.diagnostics.send(Result.Failure(failure))
            }
            runCurrent()
            assertEquals(failure, host.gateway.conversationEvents(chat).first().assertFailure())
            assertEquals(failure, host.gateway.awaitClosed(chat).assertFailure())
            coVerify(exactly = 1) { host.processes.release(host.process) }
            verify(exactly = 1) { host.device.unregister("chat") }
        }
    }

    private class Host(dispatcher: CoroutineDispatcher) {
        val process = LinuxProcessId(UUID.randomUUID())
        val output = Channel<Result<String?, String>>(Channel.UNLIMITED)
        val diagnostics = Channel<Result<String?, String>>(Channel.UNLIMITED)
        val commands = mutableListOf<JsonObject>()
        val processes = mockk<LinuxProcesses> {
            coEvery { openHost() } returns Result.Success(process)
            coEvery { nextLine(process) } coAnswers { output.receive() }
            coEvery { nextDiagnostic(process) } coAnswers { diagnostics.receive() }
            coEvery { send(process, any(), false) } coAnswers { recordCommand(secondArg()) }
            coEvery { release(process) } returns Result.Success(Unit)
        }
        val device = mockk<AndroidDeviceControl> {
            every { displayPolicy(any()) } returns Result.Success(DisplayPolicy.VirtualOnly)
            every { unregister(any()) } answers { Job().apply { complete() } }
        }
        private val storage = mockk<AgentStorage> {
            every { prepareWorker(any(), any()) } returns Result.Success(Unit)
        }
        val gateway = AgentHostGateway(processes, storage, device, dispatcher)

        suspend fun open(id: String, settings: Boolean = false) =
            gateway.open(id, "/workspace", id, settings).assertSuccess()

        fun recordCommand(line: String): Result<Unit, String> {
            commands.add(appJson.parseToJsonElement(line).jsonObject)
            return Result.Success(Unit)
        }

        fun event(session: String, type: String, fields: JsonObjectBuilder.() -> Unit = {}) {
            val envelope = buildJsonObject {
                put("sessionId", session)
                put("event", buildJsonObject { put("type", type); fields() })
            }
            check(output.trySend(Result.Success(envelope.toString())).isSuccess)
        }
    }
}
