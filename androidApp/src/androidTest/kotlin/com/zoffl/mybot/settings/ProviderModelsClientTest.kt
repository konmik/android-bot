package com.zoffl.mybot.settings

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.every
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.util.assertFailure

import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.util.appJson
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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
import com.zoffl.mybot.gateway.settings.AuthOption
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderContextBinding
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState

class ProviderModelsClientTest {
    private fun assertPartial(client: ProviderTestClient): ProviderSetupState = when (val current = client.state.value) {
        is Readiness.Partial -> current.state
        is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> throw AssertionError("Expected incomplete provider settings, got $current")
    }

    private fun hasCatalog(state: ProviderState, catalog: ProviderCatalog): Boolean = when (state) {
        is Readiness.Ready -> state.state.catalog == catalog
        is Readiness.Partial -> state.state.catalog == catalog
        Readiness.Loading, Readiness.NotSetUp -> false
    }

    @Test
    fun idleSettingsCloseAndOnlyNewQueriesReconnectWithTheirCachedCatalog() = runBlocking {
        Transport().use { first -> Transport().use { second ->
            val timer = IdleTimer()
            var connections = 0
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            waitForIdle = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers { timer.wait(firstArg()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>();
                connections++
                if (connections == 1) first.connection(owner) else second.connection(owner)

                }
            })
            val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
            try {
                assertEquals(Readiness.Loading, client.state.value)
                val initial = async(Dispatchers.IO) { client.load().assertSuccess() }
                first.respond(first.command(), catalog)
                withTimeout(5_000) { initial.await() }
                val deadline = timer.next()
                assertEquals(900_000L, deadline.duration)
                deadline.expire.complete(Unit)
                withTimeout(5_000) { first.closed.await() }
                assertEquals(catalog, assertPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, connections)
                assertTrue(second.commands.isEmpty())
                val next = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                val command = second.command()
                assertEquals(catalog, assertPartial(client).catalog)
                second.respond(command, catalog)
                assertEquals(catalog, withTimeout(5_000) { next.await() })
                assertEquals(2, connections)
            } finally { client.close() }
        } }
    }

    @Test
    fun reopeningAndNewWorkCancelOldDeadlinesAndStartFreshOnes() = runBlocking {
        Transport().use { transport ->
            val timer = IdleTimer()
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            waitForIdle = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers { timer.wait(firstArg()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            try {
                client.setUiVisible(true)
                val initial = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), ProviderCatalog())
                withTimeout(5_000) { initial.await() }
                assertTrue(timer.deadlines.isEmpty())
                client.setUiVisible(false)
                val first = timer.next()
                client.setUiVisible(true)
                withTimeout(5_000) { first.finished.await() }
                client.setUiVisible(false)
                val second = timer.next()
                first.expire.complete(Unit)
                assertFalse(transport.closed.isCompleted)
                val request = async(start = CoroutineStart.UNDISPATCHED) { client.query(ProviderQuery()).assertSuccess() }
                withTimeout(5_000) { client.state.first { it is Readiness.Partial && it.state.working } }
                assertTrue(assertPartial(client).working)
                val command = transport.command()
                withTimeout(5_000) { second.finished.await() }
                second.expire.complete(Unit)
                assertFalse(transport.closed.isCompleted)
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
                val fresh = timer.next()
                fresh.expire.complete(Unit)
                withTimeout(5_000) { transport.closed.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun authenticationContinuesWhenItsBrowserClosesTheUi() = runBlocking {
        Transport().use { transport ->
            val timer = IdleTimer()
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            waitForIdle = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers { timer.wait(firstArg()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            try {
                client.setUiVisible(true)
                val operation = TestAuthentication()
                val login = async(Dispatchers.IO) { client.signIn("native", "oauth", operation.interaction).assertSuccess() }
                val command = transport.command()
                client.setUiVisible(false)
                withTimeout(5_000) { operation.state.first { it.running } }
                assertTrue(operation.state.value.running)
                assertEquals(Readiness.Loading, client.state.value)
                assertTrue(timer.deadlines.isEmpty())
                assertTrue(transport.commands.isEmpty())
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { login.await() }
                withTimeout(5_000) { client.state.first { it is Readiness.Partial && !it.state.working } }
                assertFalse(assertPartial(client).working)
                timer.next().expire.complete(Unit)
                withTimeout(5_000) { transport.closed.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun backgroundCatalogRefreshKeepsClosedSettingsWorkingUntilItsFinalEvent() = runBlocking {
        Transport().use { transport ->
            val timer = IdleTimer()
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            waitForIdle = mockk<suspend (Long) -> Unit> { coEvery { this@mockk.invoke(any()) } coAnswers { timer.wait(firstArg()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            try {
                val refresh = async(Dispatchers.IO) { client.refresh().assertSuccess() }
                transport.respond(transport.command(), ProviderCatalog(refreshing = true))
                withTimeout(5_000) { refresh.await() }
                assertTrue(assertPartial(client).working)
                while (true) {
                    val deadline = timer.deadlines.poll() ?: break
                    deadline.expire.complete(Unit)
                    withTimeout(5_000) { deadline.finished.await() }
                }
                assertFalse(transport.closed.isCompleted)
                transport.event(buildJsonObject {
                    put("type", "catalog")
                    put("data", appJson.encodeToJsonElement(ProviderCatalog()))
                })
                withTimeout(5_000) { client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> !current.state.working
                        is Readiness.Partial -> !current.state.working
                        Readiness.Loading -> false
                        Readiness.NotSetUp -> true
                    }
                } }
                assertEquals(ProviderCatalog(), assertPartial(client).catalog)
                assertFalse(transport.closed.isCompleted)
            } finally { client.close() }
        }
    }

    @Test
    fun queuedRequestsStayWorkingAndClosingDuringConnectionAcquisitionClosesItsLateWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(owner)

                }
            })
            try {
                val first = async(Dispatchers.IO) { runCatching { client.load() } }
                withTimeout(5_000) { entered.await() }
                val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.load() } }
                assertEquals(Readiness.Loading, client.state.value)
                queued.cancelAndJoin()
                assertEquals(Readiness.Loading, client.state.value)
                client.close()
                withTimeout(5_000) { client.state.first { it == Readiness.NotSetUp } }
                assertEquals(Readiness.NotSetUp, client.state.value)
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
        val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Failure("Project service is disconnected.") } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                     Result.Failure("Unexpected connection.")
                }
            })
        try {
            assertEquals("Project service is disconnected.", client.load().assertFailure())
            assertFalse(assertPartial(client).working)
        } finally { client.close() }
    }

    @Test
    fun leavingSettingsRetainsItsCatalogAndWorkerUntilClientClose() = runBlocking {
        Transport().use { transport ->
            var connections = 0
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>();
                connections++
                transport.connection(owner)

                }
            })
            val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
            try {
                val first = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), catalog)
                assertEquals(Unit, withTimeout(5_000) { first.await() })
                assertEquals(catalog, assertPartial(client).catalog)
                assertFalse(transport.closed.isCompleted)
                assertEquals(Unit, client.load().assertSuccess())
                assertTrue(transport.commands.isEmpty())
                assertEquals(1, connections)
            } finally { client.close() }
            withTimeout(5_000) { transport.closed.await() }
        }
    }

    @Test
    fun leavingSettingsCancelsAuthenticationAndIgnoresLatePrompts() = runBlocking {
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            try {
                val operation = TestAuthentication()
                val login = async(Dispatchers.IO) { runCatching { client.signIn("native", "oauth", operation.interaction) } }
                assertEquals("login", transport.command()["type"]?.jsonPrimitive?.content)
                login.cancelAndJoin()
                withTimeout(5_000) { login.join() }
                assertTrue(login.isCancelled)
                transport.prompt(AuthPrompt("late", "secret", "Late prompt"))
                val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
                transport.event(buildJsonObject { put("type", "catalog"); put("data", appJson.encodeToJsonElement(catalog)) })
                withTimeout(5_000) { client.state.first { hasCatalog(it, catalog) } }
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
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(context) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>();
                connections++
                transport.connection(owner)

                }
            })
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
                assertEquals(canonical, assertPartial(client).catalog)
                context = context.copy(cwd = "/projects/second")
                val second = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                val command = transport.command()
                assertEquals("/projects/second", command.getValue("context").jsonObject.getValue("cwd").jsonPrimitive.content)
                transport.respond(command, projected.copy(scope = "second"))
                assertEquals("second", withTimeout(5_000) { second.await() }.scope)
                assertEquals(1, connections)
                assertFalse(transport.closed.isCompleted)
                assertEquals(canonical, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aQueryResponseAfterANewerCanonicalEventKeepsItsRowsButDoesNotEnterTheCache() = runBlocking {
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            val query = ProviderQuery(modelSearch = "matching")
            val fresh = ProviderCatalog(defaultModel = ModelRef("native", "fresh"))
            val projected = ProviderCatalog(models = listOf(AvailableModel("native", "matching", "Matching")), scope = "matching")
            try {
                val request = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                val command = transport.command()
                transport.event(buildJsonObject { put("type", "catalog"); put("data", appJson.encodeToJsonElement(fresh)) })
                withTimeout(5_000) { client.state.first { hasCatalog(it, fresh) } }
                transport.respond(command, projected)
                assertEquals(projected, withTimeout(5_000) { request.await() })
                assertEquals(fresh, assertPartial(client).catalog)
                val repeat = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                transport.respond(transport.command(), projected)
                assertEquals(projected, withTimeout(5_000) { repeat.await() })
                assertEquals(fresh, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun failedQueriesDoNotInvalidateTheCanonicalCatalogue() = runBlocking {
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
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
                assertEquals(canonical, assertPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aCompletedCatalogCannotBeReplacedByAnOlderRefreshResponse() = runBlocking {
        val continuations = LinkedBlockingQueue<Runnable>()
        val dispatcher = spyk(Dispatchers.Unconfined).apply {
            every { isDispatchNeeded(any()) } returns true
            every { dispatch(any(), any()) } answers { continuations.add(secondArg()); Unit }
        }
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            val request = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { client.refresh().assertSuccess() }
            try {
                val refreshing = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val completed = refreshing.copy(refreshing = false)
                transport.respond(transport.command(), refreshing)
                transport.event(buildJsonObject {
                    put("type", "catalog")
                    put("data", appJson.encodeToJsonElement(completed))
                })
                withTimeout(5_000) { client.state.first { hasCatalog(it, completed) } }
                assertFalse(request.isCompleted)
                while (!request.isCompleted) checkNotNull(continuations.poll(5, TimeUnit.SECONDS)).run()
                assertEquals(Unit, withTimeout(5_000) { request.await() })
                assertEquals(completed, assertPartial(client).catalog)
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
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(owner)

                }
            })
            try {
                val result = async(Dispatchers.IO) { runCatching { client.load() } }
                withTimeout(5_000) { entered.await() }
                client.close()
                release.complete(Unit)
                assertTrue(withTimeout(5_000) { result.await() }.isFailure)
                withTimeout(5_000) { transport.closed.await() }
                withTimeout(5_000) { client.state.first { it == Readiness.NotSetUp } }
                assertEquals(Readiness.NotSetUp, client.state.value)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingTheOpeningRequestDoesNotRetainItsWorker() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(owner)

                }
            })
            try {
                val request = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                withTimeout(5_000) { entered.await() }
                request.cancel()
                release.complete(Unit)
                withTimeout(5_000) { request.cancelAndJoin(); transport.closed.await() }
                assertEquals(Readiness.Loading, client.state.value)
                assertTrue(transport.commands.isEmpty())
            } finally { client.close() }
        }
    }

    @Test
    fun cancellingAQueuedLoginDoesNotStartItOrCancelTheNextAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(owner)

                }
            })
            try {
                val load = async(Dispatchers.IO) { client.load().assertSuccess() }
                withTimeout(5_000) { entered.await() }
                val cancelledOperation = TestAuthentication()
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.signIn("native", "oauth", cancelledOperation.interaction) } }
                cancelled.cancelAndJoin()
                release.complete(Unit)
                val first = transport.command()
                assertEquals("get_catalog", first.getValue("type").jsonPrimitive.content)
                transport.respond(first, ProviderCatalog())
                withTimeout(5_000) { load.await() }
                withTimeout(5_000) { cancelled.join() }
                assertTrue(cancelled.isCancelled)
                assertTrue(transport.commands.isEmpty())
                val operation = TestAuthentication()
                val next = async(Dispatchers.IO) { client.signIn("native", "oauth", operation.interaction).assertSuccess() }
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
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            transport.onCommand = { command ->
                if (command.getValue("type").jsonPrimitive.content == "auth_response") {
                    val index = prompts.indexOfFirst { it.id == command.getValue("promptId").jsonPrimitive.content }
                    transport.prompt(prompts[index + 1])
                }
            }
            try {
                val operation = TestAuthentication()
                val login = async(Dispatchers.IO) { client.signIn("native", "oauth", operation.interaction).assertSuccess() }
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
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(owner)
                }
            })
            try {
                val expected = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val request = async(Dispatchers.IO) { client.load().assertSuccess() }
                transport.respond(transport.command(), expected)
                assertEquals(Unit, withTimeout(5_000) { request.await() })
                if (fatal) transport.event(buildJsonObject { put("type", "fatal"); put("error", "Native worker disconnected.") })
                else transport.end()
                val stoppedState = withTimeout(5_000) {
                    client.state.first { current ->
                        when (current) {
                            is Readiness.Ready -> current.state.catalog.refreshError != null
                            is Readiness.Partial -> current.state.catalog?.refreshError != null
                            Readiness.Loading, Readiness.NotSetUp -> false
                        }
                    }
                }
                val stopped = when (stoppedState) {
                    is Readiness.Partial -> stoppedState.state.catalog
                    is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> throw AssertionError("Expected incomplete provider settings, got $stoppedState")
                }
                assertEquals(if (fatal) "Native worker disconnected." else "Provider settings stopped.", stopped?.refreshError)
                assertEquals(expected.models, assertPartial(client).catalog?.models)
                assertFalse(requireNotNull(assertPartial(client).catalog).refreshing)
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
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(context) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); val cwd = thirdArg<String>();
                entered.complete(cwd)
                release.await()
                transport.connection(owner)

                }
            })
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
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {binding.current()} },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.open(any(), any(), any(), any(), any()) } coAnswers {
                    val owner = thirdArg<String>(); val cwd = thirdArg<String>();
                opened.complete(cwd)
                transport.connection(owner)

                }
            })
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

    private class IdleTimer {
        class Deadline(val duration: Long) {
            val expire = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
        }

        val deadlines = LinkedBlockingQueue<Deadline>()

        suspend fun wait(duration: Long) {
            val deadline = Deadline(duration)
            deadlines.add(deadline)
            try {
                deadline.expire.await()
            } finally { deadline.finished.complete(Unit) }
        }

        suspend fun next(): Deadline = withContext(Dispatchers.IO) {
            checkNotNull(deadlines.poll(5, TimeUnit.SECONDS)) { "No idle deadline received." }
        }
    }

    private class Transport : AutoCloseable {
        @Volatile private var loginId: String? = null
        private val input = PipedInputStream(16_384)
        private val events = PipedOutputStream(input)
        val closed = CompletableDeferred<Unit>()
        val commands = LinkedBlockingQueue<JsonObject>()
        var onCommand: (JsonObject) -> Unit = {}
        private val output = run {
            val pending = ByteArrayOutputStream()
            mockk<OutputStream> {
                every { write(any<Int>()) } answers {
                    val value = firstArg<Int>()
                    synchronized(this@Transport) {
                        if (value == 10) {
                            val command = appJson.parseToJsonElement(pending.toString("UTF-8")).jsonObject
                            if (command["type"]?.jsonPrimitive?.content == "login") loginId = command.getValue("id").jsonPrimitive.content
                            commands.add(command)
                            pending.reset()
                            onCommand(command)
                        } else pending.write(value)
                    }; Unit
                }
                every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { write(it.toInt() and 255) } }
                every { write(any<ByteArray>(), any(), any()) } answers {
                    val bytes = firstArg<ByteArray>(); val offset = secondArg<Int>(); val length = thirdArg<Int>()
                    for (index in offset until offset + length) write(bytes[index].toInt() and 255)
                }
                every { flush() } returns Unit
                every { close() } answers { Unit }
            }
        }

        fun connection(owner: String) = Result.Success(AgentConnection(input, output, null, shutdown = mockk<() -> Unit> { every { this@mockk.invoke() } answers {
            end()
            testDeviceControl().unregister(owner)
            closed.complete(Unit)
        } }))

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
