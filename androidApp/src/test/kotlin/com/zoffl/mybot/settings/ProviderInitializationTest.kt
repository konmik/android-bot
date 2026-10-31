package com.zoffl.mybot.settings

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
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
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderInitializationTest {
    private val first = AvailableModel("test", "first", "First")
    private val second = AvailableModel("test", "second", "Second")
    private val configured = ProviderCatalog(models = listOf(first), defaultModel = first.ref)

    private fun assertPartial(client: ProviderModelsClient): ProviderSetupState =
        assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value).state
    private fun assertReady(client: ProviderModelsClient): ProviderSessionState =
        assertIs<Readiness.Ready<ProviderSessionState>>(client.state.value).state

    @Test
    fun repeatedLoadsReuseTheSuccessfulCatalogueAndConnection() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                assertEquals(Unit, initial.await())
                assertEquals(configured, assertPartial(client).catalog)
                repeat(3) { assertEquals(Unit, client.load().assertSuccess()) }
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun concurrentLoadsSurviveOneWaitersCancellation() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val abandoned = backgroundScope.async { client.load() }
                val waiting = backgroundScope.async { client.load().assertSuccess() }
                val command = transport.command()
                abandoned.cancelAndJoin()
                assertFalse(waiting.isCompleted)
                assertEquals(Readiness.Loading, client.state.value)
                transport.respond(command, configured)
                assertEquals(Unit, waiting.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun aFailedInitialLoadCanRetryAndThenStaysCached() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                assertEquals(Readiness.Loading, client.state.value)
                val failed = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "Unavailable")
                assertEquals("Unavailable", failed.await())
                assertNull(assertPartial(client).catalog)
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals("Unavailable", assertPartial(client).error)
                val retried = backgroundScope.async { client.load().assertSuccess() }
                val retryCommand = transport.command()
                assertEquals(Readiness.Loading, client.state.value)
                transport.respond(retryCommand, configured)
                assertEquals(Unit, retried.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertNull(assertPartial(client).error)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun emptyStartupFailureStillExplainsWhySetupIsUnavailable() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "")
                pending.await()
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals("Could not load provider settings.", assertPartial(client).error)
            } finally { client.close() }
        }
    }

    @Test
    fun lateStartupFailureCannotInvalidateANewerAuthenticatedCatalog() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                val command = transport.command()
                val latest = configured.copy(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)))
                transport.catalog(latest)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == latest
                        is Readiness.Partial -> current.state.catalog == latest
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                transport.fail(command, "Startup failed")
                pending.await()
                assertEquals(latest, assertReady(client).catalog)
                assertEquals(first, assertReady(client).defaultModel)
            } finally { client.close() }
        }
    }

    @Test
    fun authenticatedDefaultBecomesReadyAndLosingAuthenticationRequiresSetup() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val authenticated = configured.copy(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)))
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), authenticated)
                initial.await()
                assertEquals(authenticated, assertReady(client).catalog)
                assertEquals(first, assertReady(client).defaultModel)
                val signedOut = authenticated.copy(providers = authenticated.providers.map { it.copy(configured = false) })
                transport.catalog(signedOut)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == signedOut
                        is Readiness.Partial -> current.state.catalog == signedOut
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals(configured.models, assertPartial(client).catalog?.models)
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheLoadResponseWinsOverTheOlderResponse() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = second.ref)
                transport.catalog(latest)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == latest
                        is Readiness.Partial -> current.state.catalog == latest
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                transport.respond(command, configured)
                assertEquals(Unit, pending.await())
                assertEquals(latest, assertPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheSaveResponseWinsOverTheOlderResponse() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val saving = backgroundScope.async { client.setDefault(first.ref).assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = second.ref)
                transport.catalog(latest)
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> current.state.catalog == latest
                        is Readiness.Partial -> current.state.catalog == latest
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                transport.respond(command, configured)
                assertEquals(Unit, saving.await())
                assertEquals(latest, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun nativeQueryResultsStayLocalAndRepeatedQueriesUseTheCache() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val query = ProviderQuery(modelSearch = "missing")
                val projected = configured.copy(models = emptyList())
                val searching = backgroundScope.async { client.query(query).assertSuccess() }
                transport.respond(transport.command(), projected)
                assertEquals(projected, searching.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertEquals(projected, client.query(query).assertSuccess())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun authenticationPromptsAndCancellationBelongToTheirLoginOperation() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val firstLogin = client.login("first", "api_key")
                val firstRun = backgroundScope.async { firstLogin.run() }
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
                val secondRun = backgroundScope.async { secondLogin.run().assertSuccess() }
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
                assertEquals(Unit, secondRun.await())
                assertEquals(configured, assertPartial(client).catalog)
                assertFalse(secondLogin.state.value.running)
                assertNull(secondLogin.state.value.prompt)
                secondLogin.close()
            } finally { client.close() }
        }
    }

    @Test
    fun aRejectedConcurrentLoginCannotCancelTheActiveLogin() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val active = client.login("first", "api_key")
                val pending = backgroundScope.async { active.run().assertSuccess() }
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
                assertEquals(Unit, pending.await())
                assertEquals(configured, assertPartial(client).catalog)
                active.close()
            } finally { client.close() }
        }
    }

    @Test
    fun unansweredRequestsFinishExactlyAtTheVirtualTimeout() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                assertEquals("get_catalog", transport.command().getValue("type").jsonPrimitive.content)
                advanceTimeBy(59_999)
                runCurrent()
                assertFalse(pending.isCompleted)
                assertEquals(Readiness.Loading, client.state.value)
                advanceTimeBy(1)
                assertFalse(pending.isCompleted)
                runCurrent()
                assertEquals("Provider operation timed out.", pending.await())
                assertFalse(assertPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun anIdleConnectionClosesExactlyAfterFifteenVirtualMinutes() = runTest {
        Transport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client { delay(it) }
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertEquals(0, transport.closures.get())
                advanceTimeBy(1)
                assertEquals(0, transport.closures.get())
                runCurrent()
                assertEquals(1, transport.closures.get())
            } finally { client.close() }
        }
    }

    private class Transport(private val ioDispatcher: CoroutineDispatcher) : AutoCloseable {
        private val deviceControl = testDeviceControl(ioDispatcher)
        @Volatile private var loginId: String? = null
        private val input = ByteArrayInputStream(byteArrayOf())
        private val events = Channel<String>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val connections = AtomicInteger()
        val closures = AtomicInteger()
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

        fun client(waitForIdle: suspend (Long) -> Unit = { awaitCancellation() }) = ProviderModelsClient(
            { Result.Success(ProviderContext()) },
            waitForIdle,
            deviceControl = deviceControl,
            eventReader = ProviderEventReader { _, onLine ->
                for (event in events) if (!onLine(event)) break
            },
            ioDispatcher = ioDispatcher,
        ) { _, owner, _ ->
            connections.incrementAndGet()
            Result.Success(AgentConnection(input, output, null) {
                closures.incrementAndGet()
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
            check(events.trySend(tagged.toString()).isSuccess)
        }

        override fun close() { events.close(); input.close(); commands.close() }
    }
}
