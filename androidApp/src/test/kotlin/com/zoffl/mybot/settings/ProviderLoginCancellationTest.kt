package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.encodeProviderCommand
import kotlinx.coroutines.flow.receiveAsFlow
import com.zoffl.mybot.fixtures.decodeProviderFrames
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import io.mockk.*
import kotlinx.coroutines.cancelAndJoin
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.testDeviceControl
import java.io.Closeable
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
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderLoginCancellationTest {
    @Test
    fun closingAnInlineLoginCancelsItsNativeRequestAndAllowsASuccessor() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            transport.client.use { client ->
                val login = TestAuthentication()
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", login.interaction) }
                val command = transport.commands.receive()
                assertEquals("login", command.getValue("type").jsonPrimitive.content)
                running.cancelAndJoin()
                assertTrue(running.isCancelled)
                val cancellation = transport.commands.tryReceive().getOrThrow()
                assertEquals("cancel_auth", cancellation.getValue("type").jsonPrimitive.content)
                assertEquals(command.getValue("id"), cancellation.getValue("requestId"))
                val successor = TestAuthentication()
                val next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", successor.interaction) }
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
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", login.interaction) }
                val command = transport.commands.receive()
                val successor = TestAuthentication()
                lateinit var next: Deferred<Result<Unit, String>>
                running.invokeOnCompletion {
                    next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", successor.interaction) }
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
                val first = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", finished.interaction) }
                transport.respond(transport.commands.receive())
                first.await().assertSuccess()
                val successor = TestAuthentication()
                val next = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", successor.interaction) }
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
                val running = backgroundScope.async(Dispatchers.Unconfined) { client.signIn("test", "api_key", login.interaction) }
                val command = transport.commands.receive()
                val rejected = TestAuthentication()
                client.signIn("test", "api_key", rejected.interaction).assertFailure()
                assertTrue(transport.commands.tryReceive().isFailure)
                assertFalse(running.isCompleted)
                transport.respond(command)
                running.await().assertSuccess()
            }
        }
    }

    private class Transport(dispatcher: CoroutineDispatcher) : Closeable {
        private val deviceControl = testDeviceControl(dispatcher)
        private val events = Channel<JsonObject>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(ProviderContext())
            } },
            waitForIdle = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers {
                awaitCancellation()
                Unit
            } },
            deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> { coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                val owner = thirdArg<String>()
                val worker = AgentWorkerId("provider")
                every { providerEvents(worker) } returns events.receiveAsFlow().decodeProviderFrames()
                every { sendProvider(worker, any()) } answers {
                    check(commands.trySend(encodeProviderCommand(secondArg())).isSuccess)
                    Result.Success(Unit)
                }
                every { close(worker) } answers {
                    deviceControl.unregister(owner)
                    events.close()
                    Unit
                }
                coEvery { awaitClosed(worker) } returns Result.Success(Unit)
                Result.Success(worker)
            } })

        fun respond(command: JsonObject) {
            val response = buildJsonObject {
                put("type", "response")
                put("id", command.getValue("id"))
                put("success", true)
                put("data", appJson.encodeToJsonElement(ProviderCatalog()))
            }
            check(events.trySend(response).isSuccess)
        }

        override fun close() {
            events.close()
            commands.close()
        }
    }
}
