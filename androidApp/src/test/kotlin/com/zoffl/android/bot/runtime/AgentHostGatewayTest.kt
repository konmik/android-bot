package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.LinuxProcessId
import com.zoffl.android.bot.gateway.runtime.LinuxProcesses
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    fun routesTransportAndProviderFramesToTheirOwnWorkers() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val retained = host.gateway.retain().assertSuccess()
        val chat = host.open("chat")
        val provider = host.open("provider", settings = true)
        runCurrent()
        host.gateway.openSession("chat", "/workspace", "duplicate", DisplayPolicy.VirtualOnly).assertFailure()
        val command = HostCommand(JsonObject.serializer(), buildJsonObject { put("id", "history"); put("type", "get_state") })
        val cancel = HostCommand(JsonObject.serializer(), buildJsonObject { put("type", "cancel_auth"); put("requestId", "login") })
        host.gateway.send(chat, command).assertSuccess()
        host.gateway.send(provider, cancel).assertSuccess()
        host.gateway.events(HostSessionKey(999L)).first().assertFailure()
        runCurrent()
        assertEquals(listOf("chat", "provider", "chat", "provider"), host.commands.map { it.getValue("sessionId").jsonPrimitive.content })
        assertEquals("VirtualOnly", host.commands.first().getValue("displayPolicy").jsonPrimitive.content)

        host.event("unrelated", "fatal")
        host.event("chat", "ready")
        host.event("chat", "response") {
            put("id", "history")
            put("command", "get_state")
            put("success", true)
        }
        host.event("provider", "response") { put("id", "query"); put("success", false) }
        assertEquals("history", appJson.parseToJsonElement(host.gateway.events(chat).first().assertSuccess()).jsonObject.getValue("event").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("query", appJson.parseToJsonElement(host.gateway.events(provider).first().assertSuccess()).jsonObject.getValue("event").jsonObject.getValue("id").jsonPrimitive.content)

        host.gateway.closeSession(chat)
        host.gateway.closeSession(chat)
        host.gateway.send(chat, command).assertFailure()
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
    fun aReplacementWaitsForTheOldWorkerToExit() = runTest {
        val host = Host(StandardTestDispatcher(testScheduler))
        val retained = host.gateway.retain().assertSuccess()
        val first = host.open("chat")
        host.gateway.closeSession(first)
        val replacement = async { host.gateway.openSession("chat", "/workspace", "replacement", DisplayPolicy.VirtualOnly) }
        runCurrent()
        assertFalse(replacement.isCompleted)
        host.event("chat", "closed")
        host.event("chat", "fatal")
        runCurrent()
        host.gateway.awaitClosed(first).assertSuccess()
        val second = replacement.await().assertSuccess()
        host.event("chat", "closed")
        runCurrent()
        host.gateway.awaitClosed(second).assertSuccess()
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
        val command = HostCommand(JsonObject.serializer(), buildJsonObject { put("id", "request"); put("type", "get_state") })
        repeat(64) { host.gateway.send(chat, command).assertSuccess() }
        host.gateway.send(chat, command).assertFailure()
        host.gateway.openSession("second", "/workspace", "second", DisplayPolicy.VirtualOnly).assertFailure()
        host.gateway.closeSession(chat)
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
        host.gateway.closeSession(chat)
        advanceTimeBy(10_000)
        runCurrent()
        val failure = host.gateway.awaitClosed(chat).assertFailure()
        assertEquals(failure, host.gateway.awaitClosed(provider).assertFailure())
        assertEquals(failure, host.gateway.events(chat).first().assertFailure())
        assertEquals(failure, host.gateway.events(provider).first().assertFailure())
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
        val overflow = host.gateway.events(chat).toList().last().assertFailure()
        assertTrue(overflow.isNotBlank())
        host.gateway.send(provider, HostCommand(JsonObject.serializer(), buildJsonObject { put("type", "cancel_auth"); put("requestId", "login") })).assertSuccess()
        host.event("provider", "fatal")
        host.event("provider", "fatal") { put("error", "second failure") }
        host.event("provider", "ignored")
        runCurrent()
        val failure = host.gateway.events(provider).first().assertFailure()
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

        coEvery { host.processes.release(host.process) } returns Result.Success(Unit)
        val replacement = async { host.gateway.openSession("replacement", "/workspace", "replacement", DisplayPolicy.VirtualOnly) }
        runCurrent()
        val worker = replacement.await().assertSuccess()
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
        val first = async { host.gateway.openSession("chat", "/workspace", "chat", DisplayPolicy.VirtualOnly) }
        val second = async { host.gateway.openSession("provider", "/workspace", "provider", DisplayPolicy.VirtualOnly, settings = true) }
        runCurrent()
        startup.complete(Unit)
        runCurrent()
        assertEquals(first.await().assertFailure(), second.await().assertFailure())
        coVerify(exactly = 1) { host.processes.openHost() }
        host.gateway.awaitClosed(HostSessionKey(999L)).assertFailure()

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
    fun aPipeFailureEndsTheActiveWorkerAndReleasesTheHostProcess() = runTest {
        for (stream in listOf("command", "output", "diagnostics")) {
            val host = Host(StandardTestDispatcher(testScheduler))
            val chat = host.open("chat")
            runCurrent()
            val failure = "Failed to use the $stream pipe"
            when (stream) {
                "command" -> {
                    coEvery { host.processes.send(host.process, any(), false) } returns Result.Failure(failure)
                    host.gateway.send(chat, HostCommand(JsonObject.serializer(), buildJsonObject { put("id", "history"); put("type", "get_state") })).assertSuccess()
                }
                "output" -> host.output.send(Result.Failure(failure))
                else -> host.diagnostics.send(Result.Failure(failure))
            }
            runCurrent()
            assertEquals(failure, host.gateway.events(chat).first().assertFailure())
            assertEquals(failure, host.gateway.awaitClosed(chat).assertFailure())
            coVerify(exactly = 1) { host.processes.release(host.process) }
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
        private val storage = mockk<AgentStorage> {
            coEvery { prepareSession(any(), any()) } returns Result.Success(Unit)
        }
        val gateway = AgentHostGateway(processes, storage, mockDispatchers(dispatcher))

        suspend fun open(id: String, settings: Boolean = false) =
            gateway.openSession(id, "/workspace", id, DisplayPolicy.VirtualOnly, settings).assertSuccess()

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
