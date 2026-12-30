package com.zoffl.android.bot.settings
import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.working
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderModelsClientTest {
    @Test
    fun idleSettingsCloseAndOnlyNewQueriesReconnectWithTheirCachedCatalog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        ProviderHostTransport().use { first -> ProviderHostTransport().use { second ->
            var connections = 0
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(Dispatchers.IO),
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
                assertEquals(catalog, assertPartialCatalog(client))
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, connections)
                assertTrue(second.commands.isEmpty())
                val next = backgroundScope.async { client.query(ProviderQuery()).assertSuccess() }
                val command = second.command()
                assertEquals(catalog, assertPartialCatalog(client))
                second.respond(command, catalog)
                assertEquals(catalog, next.await())
                assertEquals(2, connections)
            } finally { client.close() }
        } }
    }

    @Test
    fun reopeningAndNewWorkCancelOldDeadlinesAndStartFreshOnes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(Dispatchers.IO),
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
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(Dispatchers.IO),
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
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
                deviceControl = testDeviceControl(Dispatchers.IO),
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
                assertEquals(ProviderCatalog(), assertPartialCatalog(client))
                assertFalse(transport.closed.isCompleted)
            } finally { client.close() }
        }
    }

    @Test
    fun failedServiceBindingLoadsPublishTheirErrorAndFinishWorking() = runBlocking {
        val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Failure("Project service is disconnected.") } },
            deviceControl = testDeviceControl(Dispatchers.IO),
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
        ProviderHostTransport().use { transport ->
            var connections = 0
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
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
                assertEquals(catalog, assertPartialCatalog(client))
                assertFalse(transport.closed.isCompleted)
                assertEquals(Unit, client.load().assertSuccess())
                assertTrue(transport.commands.isEmpty())
                assertEquals(1, connections)
            } finally { client.close() }
            withTimeout(5_000) { transport.closed.await() }
        }
    }

    @Test
    fun nativeQueriesCacheByCapturedWorkspaceWithoutReplacingTheSharedCatalogue() = runBlocking {
        ProviderHostTransport().use { transport ->
            var context = ProviderContext(cwd = "/projects/first")
            var connections = 0
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(context) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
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
                assertEquals(canonical, assertPartialCatalog(client))
                context = context.copy(cwd = "/projects/second")
                val second = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                val command = transport.command()
                assertEquals("/projects/second", command.getValue("context").jsonObject.getValue("cwd").jsonPrimitive.content)
                transport.respond(command, projected.copy(scope = "second"))
                assertEquals("second", withTimeout(5_000) { second.await() }.scope)
                assertEquals(1, connections)
                assertFalse(transport.closed.isCompleted)
                assertEquals(canonical, assertPartialCatalog(client))
            } finally { client.close() }
        }
    }

    @Test
    fun aQueryResponseAfterANewerCanonicalEventKeepsItsRowsButDoesNotEnterTheCache() = runBlocking {
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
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
                val request = async(Dispatchers.IO) { client.query(query).assertFailure() }
                val command = transport.command()
                transport.event(buildJsonObject { put("type", "catalog"); put("data", catalogJson(fresh)) })
                withTimeout(5_000) { client.state.first { hasCatalog(it, fresh) } }
                transport.respond(command, projected)
                assertEquals("Provider catalog changed.", withTimeout(5_000) { request.await() })
                assertEquals(fresh, assertPartialCatalog(client))
                val repeat = async(Dispatchers.IO) { client.query(query).assertSuccess() }
                transport.respond(transport.command(), projected)
                assertEquals(projected, withTimeout(5_000) { repeat.await() })
                assertEquals(fresh, assertPartialCatalog(client))
            } finally { client.close() }
        }
    }

    @Test
    fun failedQueriesDoNotInvalidateTheCanonicalCatalogue() = runBlocking {
        ProviderHostTransport().use { transport ->
            val client = ProviderHostTestClient(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers { Result.Success(ProviderContext()) } },
            deviceControl = testDeviceControl(Dispatchers.IO),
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
                assertEquals(canonical, assertPartialCatalog(client))
            } finally { client.close() }
        }
    }
}
