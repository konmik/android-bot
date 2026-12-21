package com.zoffl.mybot.settings

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.channels.Channel
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.HostCommand
import com.zoffl.mybot.gateway.runtime.HostSessionKey
import com.zoffl.mybot.gateway.runtime.hostEventEnvelope
import com.zoffl.mybot.gateway.runtime.toJsonObject
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.every
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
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
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState

@OptIn(ExperimentalCoroutinesApi::class)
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
    fun idleSettingsCloseAndOnlyNewQueriesReconnectWithTheirCachedCatalog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Transport().use { first -> Transport().use { second ->
            var connections = 0
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(),
                ioDispatcher = dispatcher,
                host = mockk<AgentHostGateway> {
                    coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                        val owner = thirdArg<String>()
                        connections++
                        if (connections == 1) first.connection(this@mockk, owner) else second.connection(this@mockk, owner)
                    }
                })
            val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
            try {
                assertEquals(Readiness.Loading, client.state.value)
                val initial = backgroundScope.async { client.load().assertSuccess() }
                first.respond(first.command(), catalog)
                initial.await()
                runCurrent()
                advanceTimeBy(900_000)
                runCurrent()
                first.closed.await()
                assertEquals(catalog, assertPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, connections)
                assertTrue(second.commands.isEmpty())
                val next = backgroundScope.async { client.query(ProviderQuery()).assertSuccess() }
                val command = second.command()
                assertEquals(catalog, assertPartial(client).catalog)
                second.respond(command, catalog)
                assertEquals(catalog, next.await())
                assertEquals(2, connections)
            } finally { client.close() }
        } }
    }

    @Test
    fun reopeningAndNewWorkCancelOldDeadlinesAndStartFreshOnes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(),
                ioDispatcher = dispatcher,
                host = mockk<AgentHostGateway> {
                    coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                        val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                    }
                })
            try {
                client.setUiVisible(true)
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), ProviderCatalog())
                initial.await()
                runCurrent()
                advanceTimeBy(900_000)
                runCurrent()
                assertFalse(transport.closed.isCompleted)
                client.setUiVisible(false)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                client.setUiVisible(true)
                runCurrent()
                advanceTimeBy(100_000)
                runCurrent()
                assertFalse(transport.closed.isCompleted)
                client.setUiVisible(false)
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                val request = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { client.query(ProviderQuery()).assertSuccess() }
                client.state.first { it is Readiness.Partial && it.state.working }
                assertTrue(assertPartial(client).working)
                val command = transport.command()
                advanceTimeBy(10_000)
                runCurrent()
                assertFalse(transport.closed.isCompleted)
                transport.respond(command, ProviderCatalog())
                request.await()
                runCurrent()
                advanceTimeBy(899_999)
                runCurrent()
                assertFalse(transport.closed.isCompleted)
                advanceTimeBy(1)
                runCurrent()
                transport.closed.await()
            } finally { client.close() }
        }
    }

    @Test
    fun authenticationContinuesWhenItsBrowserClosesTheUi() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(),
                ioDispatcher = dispatcher,
                host = mockk<AgentHostGateway> {
                    coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                        val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                    }
                })
            try {
                client.setUiVisible(true)
                val login = backgroundScope.async { client.signIn("native", "oauth").assertSuccess() }
                val command = transport.command()
                client.setUiVisible(false)
                client.authentication.state.first { it is ProviderAuthState.Active }
                assertTrue(client.authentication.state.value is ProviderAuthState.Active)
                assertEquals(Readiness.Loading, client.state.value)
                advanceTimeBy(599_000)
                runCurrent()
                assertFalse(transport.closed.isCompleted)
                assertTrue(transport.commands.isEmpty())
                transport.respond(command, ProviderCatalog())
                login.await()
                client.state.first { it is Readiness.Partial && !it.state.working }
                assertFalse(assertPartial(client).working)
                advanceTimeBy(900_000)
                runCurrent()
                transport.closed.await()
            } finally { client.close() }
        }
    }

    @Test
    fun backgroundCatalogRefreshKeepsClosedSettingsWorkingUntilItsFinalEvent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(),
                ioDispatcher = dispatcher,
                host = mockk<AgentHostGateway> {
                    coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                        val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                    }
                })
            try {
                val refresh = backgroundScope.async { client.refresh().assertSuccess() }
                transport.respond(transport.command(), ProviderCatalog(refreshing = true))
                refresh.await()
                assertTrue(assertPartial(client).working)
                advanceTimeBy(900_000)
                runCurrent()
                assertFalse(transport.closed.isCompleted)
                transport.event(buildJsonObject {
                    put("type", "catalog")
                    put("data", catalogJson(ProviderCatalog()))
                })
                client.state.first { current ->
                    when (current) {
                        is Readiness.Ready -> !current.state.working
                        is Readiness.Partial -> !current.state.working
                        Readiness.Loading -> false
                        Readiness.NotSetUp -> true
                    }
                }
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val first = async(Dispatchers.IO) { client.load() }
                withTimeout(5_000) { entered.await() }
                val queued = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.load() } }
                assertEquals(Readiness.Loading, client.state.value)
                queued.cancelAndJoin()
                assertEquals(Readiness.Loading, client.state.value)
                client.close()
                withTimeout(5_000) { client.state.first { it == Readiness.NotSetUp } }
                assertEquals(Readiness.NotSetUp, client.state.value)
                release.complete(Unit)
                withTimeout(5_000) { first.await() }.assertFailure()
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                connections++
                transport.connection(this@mockk, owner)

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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            try {
                val login = async(Dispatchers.IO) { runCatching { client.signIn("native", "oauth") } }
                assertEquals("login", transport.command()["type"]?.jsonPrimitive?.content)
                login.cancelAndJoin()
                withTimeout(5_000) { login.join() }
                assertTrue(login.isCancelled)
                transport.prompt("late", AuthPrompt("secret", "Late prompt"))
                val catalog = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")))
                transport.event(buildJsonObject { put("type", "catalog"); put("data", catalogJson(catalog)) })
                withTimeout(5_000) { client.state.first { hasCatalog(it, catalog) } }
                assertFalse(client.authentication.state.value is ProviderAuthState.Active)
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                connections++
                transport.connection(this@mockk, owner)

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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            val query = ProviderQuery(modelSearch = "matching")
            val fresh = ProviderCatalog(defaultModel = ModelRef("native", "fresh"))
            val projected = ProviderCatalog(models = listOf(AvailableModel("native", "matching", "Matching")), scope = "matching")
            try {
                val request = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                val command = transport.command()
                transport.event(buildJsonObject { put("type", "catalog"); put("data", catalogJson(fresh)) })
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            val request = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { client.refresh().assertSuccess() }
            try {
                val refreshing = ProviderCatalog(models = listOf(AvailableModel("native", "model", "Native model")), refreshing = true)
                val completed = refreshing.copy(refreshing = false)
                transport.respond(transport.command(), refreshing)
                transport.event(buildJsonObject {
                    put("type", "catalog")
                    put("data", catalogJson(completed))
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val result = async(Dispatchers.IO) { client.load() }
                withTimeout(5_000) { entered.await() }
                client.close()
                release.complete(Unit)
                withTimeout(5_000) { result.await() }.assertFailure()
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(this@mockk, owner)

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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>();
                entered.complete(Unit)
                release.await()
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val load = async(Dispatchers.IO) { client.load().assertSuccess() }
                withTimeout(5_000) { entered.await() }
                val cancelled = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.signIn("native", "oauth") } }
                cancelled.cancelAndJoin()
                release.complete(Unit)
                val first = transport.command()
                assertEquals("get_catalog", first.getValue("type").jsonPrimitive.content)
                transport.respond(first, ProviderCatalog())
                withTimeout(5_000) { load.await() }
                withTimeout(5_000) { cancelled.join() }
                assertTrue(cancelled.isCancelled)
                assertTrue(transport.commands.isEmpty())
                val next = async(Dispatchers.IO) { client.signIn("native", "oauth").assertSuccess() }
                val command = transport.command()
                assertEquals("login", command.getValue("type").jsonPrimitive.content)
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { next.await() }
                assertFalse(client.authentication.state.value is ProviderAuthState.Active)
            } finally { client.close() }
        }
    }

    @Test
    fun consecutiveNativeAuthenticationPromptsKeepTheirOwnIds(): Unit = runBlocking {
        val prompts = listOf(
            "choice" to AuthPrompt("select", "Choose a method", options = listOf(AuthOption("browser", "Browser"))),
            "profile" to AuthPrompt("text", "Enter a profile"),
            "credential" to AuthPrompt("secret", "Enter a credential"),
            "callback" to AuthPrompt("manual_code", "Enter the callback"),
        )
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
                }
            })
            transport.onCommand = { command ->
                if (command.getValue("type").jsonPrimitive.content == "auth_response") {
                    val index = prompts.indexOfFirst { it.first == command.getValue("promptId").jsonPrimitive.content }
                    val (nextId, nextPrompt) = prompts[index + 1]
                    transport.prompt(nextId, nextPrompt)
                }
            }
            try {
                val login = async(Dispatchers.IO) { client.signIn("native", "oauth").assertSuccess() }
                val command = transport.command()
                transport.prompt(prompts.first().first, prompts.first().second)
                withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == prompts.first().second } }
                for (index in 0 until prompts.lastIndex) {
                    val (previousId, _) = prompts[index]
                    val (_, next) = prompts[index + 1]
                    client.respond("native-answer-$index").assertSuccess()
                    val answer = transport.command()
                    assertEquals("auth_response", answer.getValue("type").jsonPrimitive.content)
                    assertEquals(previousId, answer.getValue("promptId").jsonPrimitive.content)
                    withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.prompt == next } }
                    transport.event(buildJsonObject { put("type", "auth_prompt_closed"); put("promptId", previousId) })
                    transport.event(buildJsonObject {
                        put("type", "auth_event")
                        put("event", buildJsonObject { put("type", "progress"); put("message", "Native step $index") })
                    })
                    val state = withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.message == "Native step $index" } } as ProviderAuthState.Active
                    assertEquals(next, state.prompt)
                    assertTrue(transport.commands.isEmpty())
                }
                transport.event(buildJsonObject { put("type", "auth_prompt_closed"); put("promptId", prompts.last().first) })
                transport.event(buildJsonObject {
                    put("type", "auth_event")
                    put("event", buildJsonObject { put("type", "progress"); put("message", "Native callback completed") })
                })
                withTimeout(5_000) { client.authentication.state.first { (it as? ProviderAuthState.Active)?.message == "Native callback completed" } }
                assertNull((client.authentication.state.value as ProviderAuthState.Active).prompt)
                client.respond("late-callback").assertSuccess()
                assertTrue(transport.commands.isEmpty())
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { login.await() }
                assertFalse(client.authentication.state.value is ProviderAuthState.Active)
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
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); transport.connection(this@mockk, owner)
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
        val original = ProviderContext("/projects/actual", ModelRef("native", "model"))
        var context = original
        val entered = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()
        Transport().use { transport ->
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(context) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); val cwd = secondArg<String>();
                entered.complete(cwd)
                release.await()
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val request = async(Dispatchers.IO) { client.load().assertSuccess() }
                assertEquals(original.cwd, withTimeout(5_000) { entered.await() })
                context = ProviderContext()
                release.complete(Unit)
                val command = transport.command()
                assertEquals(contextJson(original), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
            } finally { client.close() }
        }
    }

    @Test
    fun providerRequestsWaitForProjectContextAndUseItsProject() = runBlocking<Unit> {
        val context = CompletableDeferred<ProviderContext>()
        val actual = ProviderContext("/projects/real-project")
        Transport().use { transport ->
            val opened = CompletableDeferred<String>()
            val client = ProviderTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(context.await()) } },
            deviceControl = testDeviceControl(),
            ioDispatcher = Dispatchers.IO,
            host = mockk<AgentHostGateway> {
                coEvery { this@mockk.openSession(any(), any(), any(), any(), true) } coAnswers {
                    val owner = thirdArg<String>(); val cwd = secondArg<String>();
                opened.complete(cwd)
                transport.connection(this@mockk, owner)

                }
            })
            try {
                val request = async(start = CoroutineStart.UNDISPATCHED) { client.load().assertSuccess() }
                assertFalse(opened.isCompleted)
                context.complete(actual)
                val command = transport.command()
                assertEquals(actual.cwd, withTimeout(5_000) { opened.await() })
                assertEquals(contextJson(actual), command.getValue("context"))
                transport.respond(command, ProviderCatalog())
                withTimeout(5_000) { request.await() }
                val query = async(Dispatchers.IO) { client.query(ProviderQuery()).assertSuccess() }
                val next = transport.command()
                assertEquals(contextJson(actual), next.getValue("context"))
                transport.respond(next, ProviderCatalog())
                withTimeout(5_000) { query.await() }
            } finally { client.close() }
        }
    }

    private fun modelRefJson(model: ModelRef): JsonObject = buildJsonObject {
        put("provider", model.provider)
        put("modelId", model.modelId)
    }

    private fun modelJson(model: AvailableModel): JsonObject = buildJsonObject {
        put("provider", model.provider)
        put("modelId", model.modelId)
        put("name", model.name)
    }

    private fun contextJson(context: ProviderContext): JsonObject = buildJsonObject {
        put("cwd", context.cwd)
        put("model", context.model?.let(::modelRefJson) ?: JsonNull)
    }

    private fun catalogJson(catalog: ProviderCatalog): JsonObject = buildJsonObject {
        put("providers", JsonArray(emptyList()))
        put("models", JsonArray(catalog.models.map(::modelJson)))
        put("defaultModel", catalog.defaultModel?.let(::modelRefJson) ?: JsonNull)
        put("displayModels", JsonArray(catalog.displayModels.map(::modelJson)))
        put("providerMatches", JsonArray(catalog.providerMatches.map(::JsonPrimitive)))
        put("scope", catalog.scope)
        put("hasScopes", catalog.hasScopes)
        put("diagnostics", JsonArray(catalog.diagnostics.map(::JsonPrimitive)))
        put("refreshing", catalog.refreshing)
        catalog.refreshError?.let { put("refreshError", it) }
        catalog.selectionError?.let { put("selectionError", it) }
        catalog.connectedDraftId?.let { put("connectedDraftId", it) }
    }

    private fun promptJson(id: String, prompt: AuthPrompt): JsonObject = buildJsonObject {
        put("id", id)
        put("type", prompt.type)
        put("message", prompt.message)
        prompt.placeholder?.let { put("placeholder", it) }
        put("options", JsonArray(prompt.options.map { buildJsonObject { put("id", it.id); put("label", it.label) } }))
    }

    private inner class Transport : Closeable {
        private val nextKey = AtomicLong(0L)
        @Volatile private var loginId: String? = null
        private val events = Channel<JsonObject>(Channel.UNLIMITED)
        private val commandChannel = Channel<JsonObject>(Channel.UNLIMITED)
        val closed = CompletableDeferred<Unit>()
        val commands = LinkedBlockingQueue<JsonObject>()
        var onCommand: (JsonObject) -> Unit = {}
        fun connection(host: AgentHostGateway, owner: String): Result<HostSessionKey, String> {
            val id = HostSessionKey(nextKey.incrementAndGet())
            every { host.events(id) } returns events.receiveAsFlow().map { Result.Success(hostEventEnvelope(it)) }
            every { host.send(id, any()) } answers {
                val command = secondArg<HostCommand<*>>().toJsonObject()
                if (command["type"]?.jsonPrimitive?.content == "login") loginId = command.getValue("id").jsonPrimitive.content
                commands.add(command)
                commandChannel.trySend(command)
                onCommand(command)
                Result.Success(Unit)
            }
            every { host.closeSession(id) } answers {
                if (closed.complete(Unit)) {
                    end()
                }
            }
            coEvery { host.awaitClosed(id) } coAnswers { closed.await(); Result.Success(Unit) }
            return Result.Success(id)
        }

        suspend fun command(): JsonObject = withTimeout(5_000) {
            val next = commandChannel.receive()
            commands.poll()
            next
        }

        fun respond(command: JsonObject, catalog: ProviderCatalog) = event(buildJsonObject {
            put("type", "response")
            put("id", command.getValue("id").jsonPrimitive.content)
            put("success", true)
            put("data", catalogJson(catalog))
        })

        fun prompt(id: String, prompt: AuthPrompt) = event(buildJsonObject {
            put("type", "auth_prompt")
            put("prompt", promptJson(id, prompt))
        })

        fun event(value: JsonObject) {
            val tagged = if (value["type"]?.jsonPrimitive?.content?.startsWith("auth_") == true && "requestId" !in value)
                JsonObject(value + ("requestId" to JsonPrimitive(requireNotNull(loginId)))) else value
            check(events.trySend(tagged).isSuccess)
        }

        fun end() = events.close()
        override fun close() { end() }
    }
}
