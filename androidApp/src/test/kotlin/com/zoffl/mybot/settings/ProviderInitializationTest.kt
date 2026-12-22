package com.zoffl.mybot.settings

import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import io.mockk.coEvery
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderInitializationTest {
    private val first = AvailableModel("test", "first", "First")
    private val second = AvailableModel("test", "second", "Second")
    private val configured = ProviderCatalog(models = listOf(first), defaultModel = modelRefOf(first))

    @Test
    fun closingRejectsLoadsBeforeProjectionRuns() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var connections = 0
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                connections++
                Result.Failure("Gateway unavailable")
            }
        }
        val coordinator = ProviderSessionCoordinator(
            testDeviceControl(dispatcher),
            mockDispatchers(dispatcher),
            ProviderHostGateway(agentHost, mockDispatchers(dispatcher)),
            mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(ProviderContext()) },
            ProjectLock(mockDispatchers()),
            AppVisibility(mockDispatchers()),
        )
        val client = ProviderModelsClient(coordinator, mockDispatchers(dispatcher))
        try {
            assertEquals(Readiness.Loading, client.state.value)
            assertEquals(0, connections)
            client.close()
            assertEquals("Provider settings are closed.", client.load().assertFailure())
            runCurrent()
            assertEquals(Readiness.NotSetUp, client.state.value)
        } finally { client.close(); runCurrent() }
    }

    @Test
    fun repeatedLoadsReuseTheSuccessfulCatalogueAndConnection() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                assertEquals(Unit, initial.await())
                assertEquals(configured, assertProviderPartial(client).catalog)
                repeat(3) { assertEquals(Unit, client.load().assertSuccess()) }
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun concurrentLoadsSurviveOneWaitersCancellation() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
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
                assertEquals(configured, assertProviderPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun concurrentInitialLoadsShareTheirFailureAndTheNextLoadCanRetry() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val first = backgroundScope.async { client.load().assertFailure() }
                val second = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "Unavailable")
                assertEquals("Unavailable", first.await())
                assertEquals("Unavailable", second.await())
                assertTrue(transport.commands.tryReceive().isFailure)
                val retried = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                assertEquals(Unit, retried.await())
                assertEquals(configured, assertProviderPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aFailedInitialLoadCanRetryAndThenStaysCached() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                assertEquals(Readiness.Loading, client.state.value)
                val failed = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "Unavailable")
                assertEquals("Unavailable", failed.await())
                assertNull(assertProviderPartial(client).catalog)
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals(UiText.Literal("Unavailable"), assertProviderPartial(client).error)
                val retried = backgroundScope.async { client.load().assertSuccess() }
                val retryCommand = transport.command()
                assertTrue(assertProviderPartial(client).working)
                transport.respond(retryCommand, configured)
                assertEquals(Unit, retried.await())
                assertEquals(configured, assertProviderPartial(client).catalog)
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertNull(assertProviderPartial(client).error)
                assertEquals(Unit, client.load().assertSuccess())
                assertEquals(1, transport.connections.get())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun emptyStartupFailureStillExplainsWhySetupIsUnavailable() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertFailure() }
                transport.fail(transport.command(), "")
                pending.await()
                assertIs<Readiness.Partial<ProviderSetupState>>(client.state.value)
                assertEquals(UiText.Resource(R.string.provider_selection_error_load), assertProviderPartial(client).error)
            } finally { client.close() }
        }
    }

    @Test
    fun lateStartupFailureCannotInvalidateANewerAuthenticatedCatalog() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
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
                assertEquals(latest, assertProviderReady(client).catalog)
                assertEquals(first, assertProviderReady(client).defaultModel)
            } finally { client.close() }
        }
    }

    @Test
    fun authenticatedDefaultBecomesReadyAndLosingAuthenticationRequiresSetup() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val authenticated = configured.copy(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)))
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), authenticated)
                initial.await()
                assertEquals(authenticated, assertProviderReady(client).catalog)
                assertEquals(first, assertProviderReady(client).defaultModel)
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
                assertEquals(configured.models, assertProviderPartial(client).catalog?.models)
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheLoadResponseWinsOverTheOlderResponse() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val pending = backgroundScope.async { client.load().assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = modelRefOf(second))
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
                runCurrent()
                assertEquals(latest, assertProviderPartial(client).catalog)
                assertEquals(Unit, client.load().assertSuccess())
            } finally { client.close() }
        }
    }

    @Test
    fun anEventBeforeTheSaveResponseWinsOverTheOlderResponse() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val saving = backgroundScope.async { client.setDefault(modelRefOf(first)).assertSuccess() }
                val command = transport.command()
                val latest = configured.copy(models = listOf(first, second), defaultModel = modelRefOf(second))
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
                assertEquals(latest, assertProviderPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun nativeQueryResultsStayLocalAndRepeatedQueriesUseTheCache() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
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
                assertEquals(configured, assertProviderPartial(client).catalog)
                assertEquals(projected, client.query(query).assertSuccess())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }

    @Test
    fun aLateTimedOutResponseCannotCompleteTheNextRequestOrChangeItsCatalog() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val expired = backgroundScope.async { client.setDefault(modelRefOf(first)).assertFailure() }
                val expiredCommand = transport.command()
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals("Provider operation timed out.", expired.await())
                val saving = backgroundScope.async { client.setDefault(modelRefOf(second)).assertSuccess() }
                val currentCommand = transport.command()
                transport.respond(expiredCommand, ProviderCatalog())
                runCurrent()
                assertFalse(saving.isCompleted)
                assertEquals(configured, assertProviderPartial(client).catalog)
                val latest = configured.copy(models = listOf(first, second), defaultModel = modelRefOf(second))
                transport.respond(currentCommand, latest)
                saving.await()
                assertEquals(latest, assertProviderPartial(client).catalog)
            } finally { client.close() }
        }
    }

    @Test
    fun aDisconnectedInitialReplyCannotPublishItsCatalog() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertFailure() }
                transport.respond(transport.command(), configured)
                transport.fatal("Disconnected")
                assertEquals("Provider settings stopped.", initial.await())
                assertNull(assertProviderPartial(client).catalog)
                assertFalse(assertProviderPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun aDisconnectedReplyCannotRestartCatalogRefreshing() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            val client = transport.client()
            try {
                val initial = backgroundScope.async { client.load().assertSuccess() }
                transport.respond(transport.command(), configured)
                initial.await()
                val refresh = backgroundScope.async { client.refresh().assertFailure() }
                val command = transport.command()
                transport.respond(command, configured.copy(refreshing = true))
                transport.fatal("Disconnected")
                assertEquals("Provider settings stopped.", refresh.await())
                assertEquals(configured, assertProviderPartial(client).catalog)
                assertFalse(assertProviderPartial(client).working)
            } finally { client.close() }
        }
    }

    @Test
    fun theQueryCacheUsesContextAndEvictsTheLeastRecentlyUsedEntry() = runTest {
        ProviderInitializationTransport(StandardTestDispatcher(testScheduler)).use { transport ->
            var requestContext = ProviderContext()
            val client = transport.client(context = mockk<suspend () -> Result<ProviderContext, String>> { coEvery { this@mockk.invoke() } coAnswers {
                Result.Success(requestContext)
            } })
            try {
                val queries = (0..32).map { ProviderQuery(modelSearch = it.toString()) }
                suspend fun fetch(query: ProviderQuery) {
                    val pending = backgroundScope.async { client.query(query).assertSuccess() }
                    transport.respond(transport.command(), configured)
                    assertEquals(configured, pending.await())
                }
                for (query in queries.take(32)) fetch(query)
                client.query(queries.first()).assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
                fetch(queries.last())
                client.query(queries.first()).assertSuccess()
                assertTrue(transport.commands.tryReceive().isFailure)
                fetch(queries[1])
                requestContext = requestContext.copy(cwd = "/different")
                fetch(queries.first())
                assertTrue(transport.commands.tryReceive().isFailure)
            } finally { client.close() }
        }
    }
}
