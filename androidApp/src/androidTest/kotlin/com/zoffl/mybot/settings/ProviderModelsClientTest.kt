package com.zoffl.mybot.settings

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure

import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.serialization.appJson
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

class ProviderModelsClientTest {
    @Test
    fun idleSettingsCloseAndOnlyNewQueriesReconnectWithTheirCachedCatalog() = runBlocking {
        Transport().use { first -> Transport().use { second ->
            val timer = IdleTimer()
            var connections = 0
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, timer::wait, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ ->
                connections++
                if (connections == 1) first.connection(owner) else second.connection(owner)
            }
            val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
            try {
                assertFalse(client.state.value.working)
                val initial = async(Dispatchers.IO) { client.load().assertSuccess() }
                first.respond(first.command(), catalog)
                withTimeout(5_000) { initial.await() }
                val deadline = timer.next()
                assertEquals(900_000L, deadline.duration)
                deadline.expire.complete(Unit)
                withTimeout(5_000) { first.closed.await() }
                assertEquals(catalog, client.state.value.catalog)
                assertEquals(catalog, client.load().assertSuccess())
                assertEquals(1, connections)
                assertTrue(second.commands.isEmpty())
                val next = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                val command = second.command()
                assertEquals(catalog, client.state.value.catalog)
                second.respond(command, catalog)
                assertEquals(catalog, withTimeout(5_000) { next.await() })
                assertEquals(2, connections)
            } finally { client.close() }
        } }
    }

    @Test
    fun reopeningAndNewWorkCancelOldDeadlinesAndStartFreshOnes() = runBlocking {
        Transport().use { transport ->
            val timer = IdleTimer(ignoreCancellation = true)
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, timer::wait, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            try {
                client.setUiVisible(true)
                val initial = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), ProviderCatalog())
                withTimeout(5_000) { initial.await() }
                assertTrue(timer.deadlines.isEmpty())
                client.setUiVisible(false)
                val first = timer.next()
                client.setUiVisible(true)
                client.setUiVisible(false)
                val second = timer.next()
                first.expire.complete(Unit)
                withTimeout(5_000) { first.finished.await() }
                assertFalse(transport.closed.isCompleted)
                val request = async(start = CoroutineStart.UNDISPATCHED) { client.query(ProviderQuery()).assertSuccess() }
                assertTrue(client.state.value.working)
                val command = transport.command()
                second.expire.complete(Unit)
                withTimeout(5_000) { second.finished.await() }
                assertFalse(transport.closed.isCompleted)
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
                val fresh = timer.next()
                fresh.expire.complete(Unit)
                withTimeout(5_000) { transport.closed.await() }
            } finally {
                timer.releaseAll()
                client.close()
            }
        }
    }

    @Test
    fun authenticationContinuesWhenItsBrowserClosesTheUi() = runBlocking {
        Transport().use { transport ->
            val timer = IdleTimer()
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, timer::wait, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            try {
                client.setUiVisible(true)
                val operation = client.login("native", "oauth")
                val login = async(Dispatchers.IO) { operation.run().assertSuccess() }
                val command = transport.command()
                client.setUiVisible(false)
                assertTrue(operation.state.value.running)
                assertTrue(client.state.value.working)
                assertTrue(timer.deadlines.isEmpty())
                assertTrue(transport.commands.isEmpty())
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { login.await() }
                assertFalse(client.state.value.working)
                timer.next().expire.complete(Unit)
                withTimeout(5_000) { transport.closed.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun backgroundCatalogRefreshKeepsClosedSettingsWorkingUntilItsFinalEvent() = runBlocking {
        Transport().use { transport ->
            val timer = IdleTimer()
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, timer::wait, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            try {
                val refresh = async(Dispatchers.IO) { client.refresh().assertSuccess() }
                transport.respond(transport.command(), ProviderCatalog(refreshing = true))
                withTimeout(5_000) { refresh.await() }
                assertTrue(client.state.value.working)
                assertTrue(timer.deadlines.isEmpty())
                assertFalse(transport.closed.isCompleted)
                transport.event(buildJsonObject {
                    put("type", "catalog")
                    put("data", appJson.encodeToJsonElement(ProviderCatalog()))
                })
                withTimeout(5_000) { client.state.first { !it.working } }
                timer.next().expire.complete(Unit)
                withTimeout(5_000) { transport.closed.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun queuedRequestsStayWorkingAndClosingDuringConnectionAcquisitionClosesItsLateWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ ->
                entered.complete(Unit)
                release.await()
                transport.connection(owner)
            }
            try {
                val first = async(Dispatchers.IO) { runCatching { client.load() } }
                withTimeout(5_000) { entered.await() }
                val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.load() } }
                assertTrue(client.state.value.working)
                queued.cancelAndJoin()
                assertTrue(client.state.value.working)
                client.close()
                assertFalse(client.state.value.working)
                release.complete(Unit)
                assertTrue(withTimeout(5_000) { first.await() }.isFailure)
                withTimeout(5_000) { transport.closed.await() }
                assertTrue(transport.commands.isEmpty())
            } finally {
                release.complete(Unit)
                client.close()
            }
        }
    }

    @Test
    fun failedServiceBindingLoadsPublishTheirErrorAndFinishWorking() = runBlocking {
        val client = ProviderModelsClient({ Result.Failure("Project service is disconnected.") }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, _, _ -> Result.Failure("Unexpected connection.") }
        try {
            assertEquals("Project service is disconnected.", client.load().assertFailure())
            assertFalse(client.state.value.working)
        } finally { client.close() }
    }

    @Test
    fun leavingSettingsRetainsItsCatalogAndWorkerUntilClientClose() = runBlocking {
        Transport().use { transport ->
            var connections = 0
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ ->
                connections++
                transport.connection(owner)
            }
            val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
            try {
                val first = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), catalog)
                assertEquals(catalog, withTimeout(5_000) { first.await() })
                assertEquals(catalog, client.state.value.catalog)
                assertFalse(transport.closed.isCompleted)
                assertEquals(catalog, client.load().assertSuccess())
                assertTrue(transport.commands.isEmpty())
                assertEquals(1, connections)
            } finally { client.close() }
            withTimeout(5_000) { transport.closed.await() }
        }
    }

    @Test
    fun leavingSettingsCancelsAuthenticationAndIgnoresLatePrompts() = runBlocking {
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            try {
                val operation = client.login("native", "oauth")
                val login = async(Dispatchers.IO) { runCatching { operation.run() } }
                assertEquals("login", transport.command()["type"]?.jsonPrimitive?.content)
                operation.close()
                withTimeout(5_000) { login.join() }
                assertTrue(login.isCancelled)
                transport.prompt(AuthPrompt("late", "secret", "Late prompt"))
                val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
                transport.event(buildJsonObject { put("type", "catalog"); put("data", appJson.encodeToJsonElement(catalog)) })
                withTimeout(5_000) { client.state.first { it.catalog == catalog } }
                assertNull(operation.state.value.prompt)
                assertFalse(operation.state.value.running)
                assertFalse(transport.closed.isCompleted)
            } finally { client.close() }
        }
    }

    @Test
    fun nativeQueriesCacheByCapturedWorkspaceWithoutReplacingTheSharedCatalogue() = runBlocking {
        Transport().use { transport ->
            var context = ProviderContext(cwd = "/projects/first")
            var connections = 0
            val client = ProviderModelsClient({ Result.Success(context) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ ->
                connections++
                transport.connection(owner)
            }
            val canonical = ProviderCatalog(defaultModel = ModelRef("native", "default"))
            val query = ProviderQuery(modelSearch = "first")
            val projected = canonical.copy(scope = "first")
            try {
                val initial = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), canonical)
                withTimeout(5_000) { initial.await() }
                val first = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                transport.respond(transport.command(), projected)
                assertEquals(projected, withTimeout(5_000) { first.await() })
                assertEquals(projected, withTimeout(5_000) { client.query(query).assertSuccess() })
                assertTrue(transport.commands.isEmpty())
                assertEquals(canonical, client.state.value.catalog)
                context = context.copy(cwd = "/projects/second")
                val second = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                val command = transport.command()
                assertEquals("/projects/second", command.getValue("context").jsonObject.getValue("cwd").jsonPrimitive.content)
                transport.respond(command, projected.copy(scope = "second"))
                assertEquals("second", withTimeout(5_000) { second.await() }.scope)
                assertEquals(1, connections)
                assertFalse(transport.closed.isCompleted)
                assertEquals(canonical, client.state.value.catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aQueryResponseAfterANewerCanonicalEventKeepsItsRowsButDoesNotEnterTheCache() = runBlocking {
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            val query = ProviderQuery(modelSearch = "matching")
            val fresh = ProviderCatalog(defaultModel = ModelRef("native", "fresh"))
            val projected = ProviderCatalog(models = listOf(AvailableModel("native", "matching", "Matching")), scope = "matching")
            try {
                val request = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                val command = transport.command()
                transport.event(buildJsonObject { put("type", "catalog"); put("data", appJson.encodeToJsonElement(fresh)) })
                withTimeout(5_000) { client.state.first { it.catalog == fresh } }
                transport.respond(command, projected)
                assertEquals(projected, withTimeout(5_000) { request.await() })
                assertEquals(fresh, client.state.value.catalog)
                val repeat = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                transport.respond(transport.command(), projected)
                assertEquals(projected, withTimeout(5_000) { repeat.await() })
                assertEquals(fresh, client.state.value.catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun failedQueriesDoNotInvalidateTheCanonicalCatalogue() = runBlocking {
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            val canonical = ProviderCatalog(defaultModel = ModelRef("native", "default"))
            try {
                val load = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), canonical)
                withTimeout(5_000) { load.await() }
                val query = async(Dispatchers.IO) { client.query(ProviderQuery(modelSearch = "invalid")).assertFailure() }
                val command = transport.command()
                transport.event(buildJsonObject {
                    put("type", "response")
                    put("id", command.getValue("id").jsonPrimitive.content)
                    put("success", false)
                    put("error", "Query failed")
                })
                assertEquals("Query failed", withTimeout(5_000) { query.await() })
                assertEquals(canonical, client.state.value.catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aCompletedCatalogCannotBeReplacedByAnOlderRefreshResponse() = runBlocking {
        val continuations = LinkedBlockingQueue<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                continuations.add(block)
            }
        }
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            val request = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { client.refresh().assertSuccess() }
            try {
                val refreshing = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val completed = refreshing.copy(refreshing = false)
                transport.respond(transport.command(), refreshing)
                transport.event(buildJsonObject {
                    put("type", "catalog")
                    put("data", appJson.encodeToJsonElement(completed))
                })
                withTimeout(5_000) { client.state.first { it.catalog == completed } }
                assertFalse(request.isCompleted)
                checkNotNull(continuations.poll(5, TimeUnit.SECONDS)).run()
                assertEquals(completed, withTimeout(5_000) { request.await() })
                assertEquals(completed, client.state.value.catalog)
            } finally {
                request.cancel()
                while (true) (continuations.poll() ?: break).run()
                client.close()
            }
        }
    }

    @Test
    fun closingSettingsWhileConnectingClosesTheLateWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ ->
                entered.complete(Unit)
                release.await()
                transport.connection(owner)
            }
            try {
                val result = async(Dispatchers.IO) { runCatching { client.load() } }
                withTimeout(5_000) { entered.await() }
                client.close()
                release.complete(Unit)
                assertTrue(withTimeout(5_000) { result.await() }.isFailure)
                withTimeout(5_000) { transport.closed.await() }
                assertNull(client.state.value.catalog)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingTheOpeningRequestDoesNotRetainItsWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ ->
                entered.complete(Unit)
                release.await()
                transport.connection(owner)
            }
            try {
                val request = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                withTimeout(5_000) { entered.await() }
                request.cancel()
                release.complete(Unit)
                withTimeout(5_000) { request.cancelAndJoin(); transport.closed.await() }
                assertNull(client.state.value.catalog)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingAQueuedLoginDoesNotStartItOrCancelTheNextAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ ->
                entered.complete(Unit)
                release.await()
                transport.connection(owner)
            }
            try {
                val load = async(Dispatchers.IO) { client.load().assertSuccess() }
                withTimeout(5_000) { entered.await() }
                val cancelledOperation = client.login("native", "oauth")
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { runCatching { cancelledOperation.run() } }
                cancelledOperation.close()
                release.complete(Unit)
                val first = transport.command()
                assertEquals("get_catalog", first.getValue("type").jsonPrimitive.content)
                transport.respond(first, ProviderCatalog())
                withTimeout(5_000) { load.await() }
                withTimeout(5_000) { cancelled.join() }
                assertTrue(cancelled.isCancelled)
                assertTrue(transport.commands.isEmpty())
                val operation = client.login("native", "oauth")
                val next = async(Dispatchers.IO) { operation.run().assertSuccess() }
                val command = transport.command()
                assertEquals("login", command.getValue("type").jsonPrimitive.content)
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { next.await() }
                assertFalse(operation.state.value.running)
            } finally { client.close() }
        }
    }

    @Test
    fun consecutiveNativeAuthenticationPromptsKeepTheirOwnIds(): Unit = runBlocking {
        val prompts = listOf(
            AuthPrompt("choice", "select", "Choose a method", options = listOf(AuthOption("browser", "Browser"))),
            AuthPrompt("profile", "text", "Enter a profile"),
            AuthPrompt("credential", "secret", "Enter a credential"),
            AuthPrompt("callback", "manual_code", "Enter the callback"),
        )
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            transport.onCommand = { command ->
                if (command.getValue("type").jsonPrimitive.content == "auth_response") {
                    val index = prompts.indexOfFirst { it.id == command.getValue("promptId").jsonPrimitive.content }
                    transport.prompt(prompts[index + 1])
                }
            }
            try {
                val operation = client.login("native", "oauth")
                val login = async(Dispatchers.IO) { operation.run().assertSuccess() }
                val command = transport.command()
                transport.prompt(prompts.first())
                withTimeout(5_000) { operation.state.first { it.prompt?.id == prompts.first().id } }
                for (index in 0 until prompts.lastIndex) {
                    val previous = prompts[index]
                    val next = prompts[index + 1]
                    operation.respond(previous.id, "native-answer-$index").assertSuccess()
                    val answer = transport.command()
                    assertEquals("auth_response", answer.getValue("type").jsonPrimitive.content)
                    assertEquals(previous.id, answer.getValue("promptId").jsonPrimitive.content)
                    withTimeout(5_000) { operation.state.first { it.prompt?.id == next.id } }
                    transport.event(buildJsonObject { put("type", "auth_prompt_closed"); put("promptId", previous.id) })
                    transport.event(buildJsonObject {
                        put("type", "auth_event")
                        put("event", buildJsonObject { put("type", "progress"); put("message", "Native step $index") })
                    })
                    val state = withTimeout(5_000) { operation.state.first { it.message == "Native step $index" } }
                    assertEquals(next, state.prompt)
                    operation.respond(previous.id, "stale-answer").assertSuccess()
                    assertEquals(next, operation.state.value.prompt)
                    assertTrue(transport.commands.isEmpty())
                }
                transport.event(buildJsonObject { put("type", "auth_prompt_closed"); put("promptId", prompts.last().id) })
                transport.event(buildJsonObject {
                    put("type", "auth_event")
                    put("event", buildJsonObject { put("type", "progress"); put("message", "Native callback completed") })
                })
                withTimeout(5_000) { operation.state.first { it.message == "Native callback completed" } }
                assertNull(operation.state.value.prompt)
                operation.respond(prompts.last().id, "late-callback").assertSuccess()
                assertTrue(transport.commands.isEmpty())
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { login.await() }
                assertFalse(operation.state.value.running)
            } finally { client.close() }
        }
    }

    @Test
    fun aStoppedWorkerEndsRefreshAndKeepsTheReceivedCatalog() = runBlocking {
        for (fatal in listOf(false, true)) Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(ProviderContext()) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, _ -> transport.connection(owner) }
            try {
                val expected = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val request = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), expected)
                assertEquals(expected, withTimeout(5_000) { request.await() })
                if (fatal) transport.event(buildJsonObject { put("type", "fatal"); put("error", "Native worker disconnected.") })
                else transport.end()
                val stopped = withTimeout(5_000) { client.state.first { it.catalog?.refreshError != null }.catalog }
                assertEquals(if (fatal) "Native worker disconnected." else "Provider settings stopped.", stopped?.refreshError)
                assertEquals(expected.models, client.state.value.catalog?.models)
                assertFalse(requireNotNull(client.state.value.catalog).refreshing)
            } finally { client.close() }
        }
    }

    @Test
    fun connectionAndCommandUseTheSameCapturedProject(): Unit = runBlocking {
        val original = ProviderContext("project-session", "/projects/actual", ModelRef("native", "model"))
        var context = original
        val entered = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderModelsClient({ Result.Success(context) }, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, cwd ->
                entered.complete(cwd)
                release.await()
                transport.connection(owner)
            }
            try {
                val request = async(Dispatchers.IO) { client.load().assertSuccess() }
                assertEquals(original.cwd, withTimeout(5_000) { entered.await() })
                context = ProviderContext()
                release.complete(Unit)
                val command = transport.command()
                assertEquals(appJson.encodeToJsonElement(original), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun providerRequestsWaitForTheRealServiceBindingAndKeepItsProject() = runBlocking {
        val binding = ProviderContextBinding()
        val actual = ProviderContext("session", "/projects/real-project")
        Transport().use { transport ->
            val opened = CompletableDeferred<String>()
            val client = ProviderModelsClient(binding::current, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO) { _, owner, cwd ->
                opened.complete(cwd)
                transport.connection(owner)
            }
            try {
                val request = async(start = CoroutineStart.UNDISPATCHED) { client.load().assertSuccess() }
                assertFalse(opened.isCompleted)
                binding.bind { Result.Success(actual) }
                val command = transport.command()
                assertEquals(actual.cwd, withTimeout(5_000) { opened.await() })
                assertEquals(appJson.encodeToJsonElement(actual), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
                val query = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                val next = transport.command()
                assertEquals(appJson.encodeToJsonElement(actual), next.getValue("context"))
                transport.respond(next, ProviderCatalog())
                withTimeout(5_000) { query.await() }
                binding.disconnect()
                binding.current().assertFailure()
                val rebound = actual.copy(sessionId = "other", cwd = "/projects/other")
                binding.bind { Result.Success(rebound) }
                assertEquals(rebound, binding.current().assertSuccess())
            } finally { client.close() }
        }
    }

    private class IdleTimer(private val ignoreCancellation: Boolean = false) {
        class Deadline(val duration: Long) {
            val expire = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
        }

        val deadlines = LinkedBlockingQueue<Deadline>()
        private val all = LinkedBlockingQueue<Deadline>()

        suspend fun wait(duration: Long) {
            val deadline = Deadline(duration)
            all.add(deadline)
            deadlines.add(deadline)
            try {
                if (ignoreCancellation) withContext(NonCancellable) { deadline.expire.await() }
                else deadline.expire.await()
            } finally { deadline.finished.complete(Unit) }
        }

        suspend fun next(): Deadline = withContext(Dispatchers.IO) {
            checkNotNull(deadlines.poll(5, TimeUnit.SECONDS)) { "No idle deadline received." }
        }

        fun releaseAll() = all.forEach { it.expire.complete(Unit) }
    }

    private class Transport : AutoCloseable {
        @Volatile private var loginId: String? = null
        private val input = PipedInputStream(16_384)
        private val events = PipedOutputStream(input)
        val closed = CompletableDeferred<Unit>()
        val commands = LinkedBlockingQueue<JsonObject>()
        var onCommand: (JsonObject) -> Unit = {}
        private val output = object : OutputStream() {
            private val pending = ByteArrayOutputStream()
            override fun write(value: Int) {
                if (value == 10) {
                    val command = appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject
                    if (command["type"]?.jsonPrimitive?.content == "login") loginId = command.getValue("id").jsonPrimitive.content
                    commands.add(command)
                    pending.reset()
                    onCommand(command)
                } else pending.write(value)
            }
        }

        fun connection(owner: String) = Result.Success(AgentConnection(input, output, null) {
            end()
            testDeviceControl().unregister(owner)
            closed.complete(Unit)
        })

        suspend fun command(): JsonObject = withContext(Dispatchers.IO) {
            checkNotNull(commands.poll(5, TimeUnit.SECONDS)) { "No command received." }
        }

        fun respond(command: JsonObject, catalog: ProviderCatalog) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id").jsonPrimitive.content)
            put("success", true)
            put("data", appJson.encodeToJsonElement(catalog))
        })

        fun prompt(prompt: AuthPrompt) = event(buildJsonObject {
            put("type", "auth_prompt")
            put("prompt", appJson.encodeToJsonElement(prompt))
        })

        fun event(value: JsonObject) {
            val tagged = if (value["type"]?.jsonPrimitive?.content?.startsWith("auth_") == true && "requestId" !in value)
                JsonObject(value + ("requestId" to JsonPrimitive(requireNotNull(loginId)))) else value
            events.write((tagged.toString() + "\n").toByteArray())
            events.flush()
        }

        fun end() = events.close()
        override fun close() { end(); input.close() }
    }
}
