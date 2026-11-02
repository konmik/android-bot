package com.zoffl.mybot.settings

import kotlinx.coroutines.cancelAndJoin
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.testDeviceControl
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.settings.ProviderEventReader
import com.zoffl.mybot.stateful.settings.receive

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderLoginCancellationTest {
    @Test
    fun closingAnInlineLoginCancelsItsNativeRequestAndAllowsASuccessor() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            transport.client.use { client ->
                val login = TestAuthentication()
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", login) }
                val command = transport.commands.receive()
                assertEquals("login", command.getValue("type").jsonPrimitive.content)
                running.cancelAndJoin()
                assertTrue(running.isCancelled)
                val cancellation = transport.commands.tryReceive().getOrThrow()
                assertEquals("cancel_auth", cancellation.getValue("type").jsonPrimitive.content)
                assertEquals(command.getValue("id"), cancellation.getValue("requestId"))
                val successor = TestAuthentication()
                val next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", successor) }
                val nextCommand = transport.commands.receive()
                assertEquals("login", nextCommand.getValue("type").jsonPrimitive.content)
                transport.respond(nextCommand)
                next.await().assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
            }
        }
    }

    @Test
    fun aSuccessorStartsOnlyAfterTheOldCancellationIsSent() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            transport.client.use { client ->
                val login = TestAuthentication()
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", login) }
                val command = transport.commands.receive()
                val successor = TestAuthentication()
                lateinit var next: Deferred<Result<Unit, String>>
                running.invokeOnCompletion {
                    next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", successor) }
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
            }
        }
    }

    @Test
    fun closingAFinishedLoginDoesNotSendCancellationDuringItsSuccessor() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            transport.client.use { client ->
                val finished = TestAuthentication()
                val first = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", finished) }
                transport.respond(transport.commands.receive())
                first.await().assertSuccess()
                val successor = TestAuthentication()
                val next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", successor) }
                val command = transport.commands.receive()
                first.cancelAndJoin()
                assertTrue(transport.commands.tryReceive().isFailure)
                assertFalse(next.isCompleted)
                transport.respond(command)
                next.await().assertSuccess()
            }
        }
    }

    @Test
    fun closingARejectedLoginDoesNotCancelTheActiveNativeRequest() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            transport.client.use { client ->
                val login = TestAuthentication()
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", login) }
                val command = transport.commands.receive()
                val rejected = TestAuthentication()
                client.signIn("test", "api_key", rejected).assertFailure()
                assertTrue(transport.commands.tryReceive().isFailure)
                assertFalse(running.isCompleted)
                transport.respond(command)
                running.await().assertSuccess()
            }
        }
    }

    private class Transport(dispatcher: CoroutineDispatcher) : AutoCloseable {
        private val deviceControl = testDeviceControl(dispatcher)
        private val events = Channel<String>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        private val output = object : OutputStream() {
            private val pending = ByteArrayOutputStream()
            override fun write(value: Int) {
                if (value == 10) {
                    val command = appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject
                    pending.reset()
                    check(commands.trySend(command).isSuccess)
                } else pending.write(value)
            }
        }
        val client = ProviderTestClient(
            context = { Result.Success(ProviderContext()) },
            waitForIdle = { awaitCancellation() },
            deviceControl = deviceControl,
            eventReader = ProviderEventReader { _, onLine ->
                for (event in events) if (!onLine(event)) break
            },
            ioDispatcher = dispatcher,
        ) { _, owner, _ ->
            Result.Success(AgentConnection(ByteArrayInputStream(byteArrayOf()), output, null) {
                deviceControl.unregister(owner)
                events.close()
            })
        }

        fun respond(command: JsonObject) {
            val response = buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                put("success", true)
                put("data", appJson.encodeToJsonElement(ProviderCatalog()))
            }
            check(events.trySend(response.toString()).isSuccess)
        }

        override fun close() {
            events.close()
            commands.close()
        }
    }
}
