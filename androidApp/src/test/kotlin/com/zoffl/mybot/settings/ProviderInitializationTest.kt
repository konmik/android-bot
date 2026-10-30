package com.zoffl.mybot.settings

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderInitializationTest {
    private val first = AvailableModel("test", "first", "First")
    private val second = AvailableModel("test", "second", "Second")
    private val configured = ProviderCatalog(models = listOf(first), defaultModel = first.ref)

    @Test
    fun repeatedLoadsReuseTheSuccessfulCatalogueAndConnection() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                assertEquals(configured, initial.await())
                repeat(3) { assertEquals(configured, client.load().assertSuccess()) }
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun concurrentLoadsSurviveOneWaitersCancellation() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val abandoned = backgroundScope.async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { client.load() }
                val waiting = backgroundScope.async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { client.load().assertSuccess() }
                val command = transport.command()
                abandoned.cancelAndJoin()
                assertFalse(waiting.isCompleted)
                transport.respond(command, configured)
                assertEquals(configured, waiting.await())
                assertEquals(configured, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun aFailedInitialLoadCanRetryAndThenStaysCached() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val failed = backgroundScope.async(Dispatchers.IO) { client.load().assertFailure() }
                transport.fail(transport.command(), "Unavailable")
                assertEquals("Unavailable", failed.await())
                assertNull(client.state.value.catalog)
                val retried = backgroundScope.async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                assertEquals(configured, retried.await())
                assertEquals(configured, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheLoadResponseWinsOverTheOlderResponse() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async(Dispatchers.IO) { client.load().assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = second.ref)
                transport.catalog(latest)
                client.state.first { it.catalog == latest }
                transport.respond(command, configured)
                assertEquals(latest, pending.await())
                assertEquals(latest, client.state.value.catalog)
                assertEquals(latest, client.load().assertSuccess())
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheSaveResponseWinsOverTheOlderResponse() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val saving = backgroundScope.async(Dispatchers.IO) { client.setDefault(first.ref).assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = second.ref)
                transport.catalog(latest)
                client.state.first { it.catalog == latest }
                transport.respond(command, configured)
                assertEquals(latest, saving.await())
                assertEquals(latest, client.state.value.catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun nativeQueryResultsStayLocalAndRepeatedQueriesUseTheCache() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val query = ProviderQuery(modelSearch = "missing")
                val projected = configured.copy(models = emptyList())
                val searching = backgroundScope.async(Dispatchers.IO) { client.query(query).assertSuccess() }
                transport.respond(transport.command(), projected)
                assertEquals(projected, searching.await())
                assertEquals(configured, client.state.value.catalog)
                assertEquals(projected, client.query(query).assertSuccess())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun authenticationPromptsAndCancellationBelongToTheirLoginOperation() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val firstLogin = client.login("first", "api_key")
                val firstRun = backgroundScope.async(Dispatchers.IO) { firstLogin.run() }
                val firstCommand = transport.command()
                assertEquals("login", firstCommand["type"]?.jsonPrimitive?.content)
                val firstPrompt = AuthPrompt("first-prompt", "secret", "First key")
                transport.prompt(firstPrompt)
                firstLogin.state.first { it.prompt == firstPrompt }
                firstLogin.close()
                firstRun.join()
                assertTrue(firstRun.isCancelled)
                val cancellation = transport.command("cancel_auth")
                assertEquals(firstCommand.getValue("id").jsonPrimitive.content, cancellation.getValue("requestId").jsonPrimitive.content)
                val secondLogin = client.login("second", "api_key")
                val secondRun = backgroundScope.async(Dispatchers.IO) { secondLogin.run().assertSuccess() }
                val secondCommand = transport.command("login")
                val secondPrompt = AuthPrompt("second-prompt", "secret", "Second key")
                transport.prompt(secondPrompt)
                secondLogin.state.first { it.prompt == secondPrompt }
                transport.lateAuthentication(firstCommand.getValue("id").jsonPrimitive.content, firstPrompt)
                transport.progress(secondCommand.getValue("id").jsonPrimitive.content, "Current login")
                secondLogin.state.first { it.message == "Current login" }
                assertEquals(secondPrompt, secondLogin.state.value.prompt)
                assertNull(secondLogin.state.value.url)
                assertNull(firstLogin.state.value.prompt)
                firstLogin.respond(secondPrompt.id, "wrong operation").assertSuccess()
                secondLogin.respond(firstPrompt.id, "stale prompt").assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
                secondLogin.respond(secondPrompt.id, "answer").assertSuccess()
                val response = transport.command()
                assertEquals("auth_response", response.getValue("type").jsonPrimitive.content)
                assertEquals(secondPrompt.id, response.getValue("promptId").jsonPrimitive.content)
                assertEquals("answer", response.getValue("value").jsonPrimitive.content)
                transport.respond(secondCommand, configured)
                assertEquals(configured, secondRun.await())
                assertFalse(secondLogin.state.value.running)
                assertNull(secondLogin.state.value.prompt)
                secondLogin.close()
            } finally { client.close() }
        }
    }

    @Test
    fun aRejectedConcurrentLoginCannotCancelTheActiveLogin() = runTest {
        Transport().use { transport ->
            val client = transport.client()
            try {
                val active = client.login("first", "api_key")
                val pending = backgroundScope.async(Dispatchers.IO) { active.run().assertSuccess() }
                val command = transport.command()
                val rejected = client.login("second", "api_key")
                rejected.run().assertFailure()
                rejected.close()
                val prompt = AuthPrompt("active-prompt", "secret", "Key")
                transport.prompt(prompt)
                active.state.first { it.prompt == prompt }
                assertTrue(active.state.value.running)
                assertTrue(transport.commands.tryReceive().isFailure)
                transport.respond(command, configured)
                assertEquals(configured, pending.await())
                active.close()
            } finally { client.close() }
        }
    }

    private class Transport : AutoCloseable {
        private val deviceControl = testDeviceControl()
        @Volatile private var loginId: String? = null
        private val input = PipedInputStream(16_384)
        private val events = PipedOutputStream(input)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val connections = AtomicInteger()
        private val output = object : OutputStream() {
            private val pending = ByteArrayOutputStream()
            override fun write(value: Int) {
                if (value == 10) {
                    val command = appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject
                    if (command["type"]?.jsonPrimitive?.content == "login") loginId = command.getValue("id").jsonPrimitive.content
                    pending.reset()
                    check(commands.trySend(command).isSuccess)
                } else pending.write(value)
            }
        }

        fun client() = ProviderModelsClient({ Result.Success(ProviderContext()) }, { awaitCancellation() }, deviceControl = deviceControl) { _, owner, _ ->
            connections.incrementAndGet()
            Result.Success(AgentConnection(input, output, null) {
                events.close()
                deviceControl.unregister(owner)
            })
        }

        suspend fun command(type: String? = null): JsonObject {
            while (true) {
                val command = commands.receive()
                if (type == null || command.getValue("type").jsonPrimitive.content == type) return command
                assertEquals("cancel_auth", command.getValue("type").jsonPrimitive.content)
            }
        }

        fun respond(command: JsonObject, catalog: ProviderCatalog) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id").jsonPrimitive.content)
            put("success", true)
            put("data", appJson.encodeToJsonElement(catalog))
        })

        fun fail(command: JsonObject, message: String) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id").jsonPrimitive.content)
            put("success", false)
            put("error", message)
        })

        fun catalog(catalog: ProviderCatalog) = event(buildJsonObject {
            put("type", "catalog")
            put("data", appJson.encodeToJsonElement(catalog))
        })

        fun prompt(prompt: AuthPrompt) = event(buildJsonObject {
            put("type", "auth_prompt")
            put("prompt", appJson.encodeToJsonElement(prompt))
        })

        fun lateAuthentication(requestId: String, prompt: AuthPrompt) {
            event(buildJsonObject {
                put("type", "auth_prompt")
                put("requestId", requestId)
                put("prompt", appJson.encodeToJsonElement(prompt))
            })
            event(buildJsonObject {
                put("type", "auth_event")
                put("requestId", requestId)
                put("event", buildJsonObject { put("url", "https://previous.example"); put("message", "Previous login") })
            })
        }

        fun progress(requestId: String, message: String) = event(buildJsonObject {
            put("type", "auth_event")
            put("requestId", requestId)
            put("event", buildJsonObject { put("message", message) })
        })

        private fun event(value: JsonObject) {
            val tagged = if (value["type"]?.jsonPrimitive?.content?.startsWith("auth_") == true && "requestId" !in value)
                JsonObject(value + ("requestId" to JsonPrimitive(requireNotNull(loginId)))) else value
            events.write((tagged.toString() + "\n").toByteArray())
            events.flush()
        }

        override fun close() { events.close(); input.close(); commands.close() }
    }
}
