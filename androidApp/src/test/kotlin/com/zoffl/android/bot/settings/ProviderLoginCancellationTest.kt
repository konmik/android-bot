package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.Closeable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderLoginCancellationTest {
    @Test
    fun closingAnInlineLoginCancelsItsNativeRequestAndAllowsASuccessor() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client
            try {
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key") }
                val command = transport.commands.receive()
                assertEquals("login", command.getValue("type").jsonPrimitive.content)
                running.cancelAndJoin()
                assertTrue(running.isCancelled)
                val cancellation = transport.commands.tryReceive().getOrThrow()
                assertEquals("cancel_auth", cancellation.getValue("type").jsonPrimitive.content)
                assertEquals(command.getValue("id"), cancellation.getValue("requestId"))
                val next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key") }
                val nextCommand = transport.commands.receive()
                assertEquals("login", nextCommand.getValue("type").jsonPrimitive.content)
                transport.respond(nextCommand)
                next.await().assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun aSuccessorStartsOnlyAfterTheOldCancellationIsSent() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client
            try {
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key") }
                val command = transport.commands.receive()
                lateinit var next: Deferred<Result<Unit, String>>
                running.invokeOnCompletion {
                    next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key") }
                }
                running.cancelAndJoin()
                val cancellation = transport.commands.tryReceive().getOrThrow()
                assertEquals("cancel_auth", cancellation.getValue("type").jsonPrimitive.content)
                assertEquals(command.getValue("id"), cancellation.getValue("requestId"))
                val nextCommand = transport.commands.tryReceive().getOrThrow()
                assertEquals("login", nextCommand.getValue("type").jsonPrimitive.content)
                assertNotEquals(command.getValue("id"), nextCommand.getValue("id"))
                assertFalse(next.isCompleted)
                transport.respond(nextCommand)
                next.await().assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun closingAFinishedLoginDoesNotSendCancellationDuringItsSuccessor() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client
            try {
                val first = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key") }
                transport.respond(transport.commands.receive())
                first.await().assertSuccess()
                val next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key") }
                val command = transport.commands.receive()
                first.cancelAndJoin()
                assertTrue(transport.commands.tryReceive().isFailure)
                assertFalse(next.isCompleted)
                transport.respond(command)
                next.await().assertSuccess()
            } finally { client.close() }
        }
    }

    @Test
    fun closingARejectedLoginDoesNotCancelTheActiveNativeRequest() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client
            try {
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key") }
                val command = transport.commands.receive()
                client.signIn("test", "api_key").assertFailure()
                assertTrue(transport.commands.tryReceive().isFailure)
                assertFalse(running.isCompleted)
                transport.respond(command)
                running.await().assertSuccess()
            } finally { client.close() }
        }
    }

    private class Transport(dispatcher: CoroutineDispatcher) : Closeable {
        private val deviceControl = testDeviceControl(dispatcher)
        private val events = Channel<Result<JsonObject, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        private val worker = HostSessionKey(1L)
        private val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(worker)
            every { events(worker) } returns events.receiveAsFlow().map { it.map(::hostEventEnvelope) }
            every { send(worker, any()) } answers {
                check(commands.trySend(secondArg<HostCommand<*>>().toJsonObject()).isSuccess)
                Result.Success(Unit)
            }
            every { closeSession(worker) } answers {
                events.close()
                Unit
            }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val client = ProviderTestClient(
            context = { Result.Success(ProviderContext()) },
            deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = ProviderHostGateway(agentHost, mockDispatchers(dispatcher)),
        )

        fun respond(command: JsonObject) {
            val response = buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                put("success", true)
                put("data", ProviderCatalog().toWireJson())
            }
            check(events.trySend(Result.Success(response)).isSuccess)
        }

        override fun close() {
            events.close()
            commands.close()
        }
    }
}
