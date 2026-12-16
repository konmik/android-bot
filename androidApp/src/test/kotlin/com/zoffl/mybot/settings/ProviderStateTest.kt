package com.zoffl.mybot.settings

import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderHostEvent
import com.zoffl.mybot.gateway.settings.ProviderHostGateway
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderCoordinatorState
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderModelsStore
import com.zoffl.mybot.stateful.settings.ProviderQueryResult
import com.zoffl.mybot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderStateTest {
    private fun currentCatalog(client: ProviderModelsClient): ProviderCatalog? = when (val current = client.state.value) {
        is Readiness.Ready -> current.state.catalog
        is Readiness.Partial -> current.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }

    @Test
    fun aQueryReplyFromBeforeACatalogueRefreshCannotBeReusedAsCurrentRows() = runTest {
        val context = ProviderContext(cwd = "/projects/project")
        val query = ProviderQuery(modelSearch = "model")
        val previous = ProviderCatalog(models = listOf(AvailableModel("provider", "old", "Old")))
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "new", "New")))
        val coordState = MutableStateFlow(ProviderCoordinatorState(connected = true, catalog = previous, catalogVersion = 1L))
        var calls = 0
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { resolveContext() } returns Result.Success(context)
            coEvery { queryCatalog(context, query) } coAnswers {
                calls++
                if (calls == 1) {
                    coordState.value = coordState.value.copy(catalog = refreshed, catalogVersion = 2L)
                    runCurrent()
                    Result.Success(ProviderQueryResult(context, previous, 1L, stale = true))
                } else {
                    Result.Success(ProviderQueryResult(context, refreshed, 2L, stale = false))
                }
            }
        }
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val client = ProviderModelsClient(coordinator, ProviderModelsStore(coordinator, dispatchers), dispatchers)
        runCurrent()
        assertEquals(previous, client.query(query).assertSuccess())
        assertEquals(refreshed, currentCatalog(client))
        assertEquals(refreshed, client.query(query).assertSuccess())
        assertEquals(refreshed, client.query(query).assertSuccess())
        assertEquals(2, calls)
        coordState.value = coordState.value.copy(available = false)
        runCurrent()
    }

    @Test
    fun replacingTheProviderConnectionRejectsRepliesFromItsPreviousSource() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        val current = ProviderCatalog(models = listOf(AvailableModel("provider", "current", "Current")))
        val updated = current.copy(scope = "replacement")
        var connected = false
        var calls = 0
        val staleReply = CompletableDeferred<Unit>()
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            every { isConnected() } answers { connected }
            coEvery { connect(any(), any(), any()) } coAnswers { connected = true; Result.Success(Unit) }
            coEvery { disconnect() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { close() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { getCatalog(any()) } coAnswers {
                calls++
                when (calls) {
                    1 -> Result.Success(current)
                    2 -> {
                        staleReply.await()
                        Result.Success(ProviderCatalog())
                    }
                    else -> Result.Success(updated)
                }
            }
        }
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(ProviderContext()) }
        val coordinator = ProviderSessionCoordinator(testDeviceControl(dispatcher), mockDispatchers(dispatcher), host, sessions, ProjectLock(mockDispatchers()), AppVisibility(mockDispatchers()))
        val client = ProviderModelsClient(coordinator, ProviderModelsStore(coordinator, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        try {
            coordinator.getCatalog().assertSuccess()
            runCurrent()
            assertEquals(current, currentCatalog(client))
            val stale = async { coordinator.getCatalog() }
            runCurrent()
            connected = false
            hostEvents.tryEmit(ProviderHostEvent.Disconnected("replaced"))
            runCurrent()
            staleReply.complete(Unit)
            stale.await().assertFailure()
            runCurrent()
            assertEquals(current, currentCatalog(client))
            coordinator.getCatalog().assertSuccess()
            runCurrent()
            assertEquals(updated, currentCatalog(client))
        } finally {
            client.close()
            runCurrent()
        }
    }

    @Test
    fun cachedQueriesFollowRefreshStatusButAreInvalidatedByChangedModels() = runTest {
        val context = ProviderContext()
        val query = ProviderQuery(modelSearch = "first")
        val model = AvailableModel("provider", "first", "First")
        val catalog = ProviderCatalog(models = listOf(model))
        val coordState = MutableStateFlow(ProviderCoordinatorState(connected = true, catalog = catalog, catalogVersion = 1L))
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { resolveContext() } returns Result.Success(context)
            coEvery { queryCatalog(context, query) } answers {
                Result.Success(ProviderQueryResult(context, catalog, coordState.value.catalogVersion, stale = false))
            }
        }
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val client = ProviderModelsClient(coordinator, ProviderModelsStore(coordinator, dispatchers), dispatchers)
        runCurrent()
        assertEquals(catalog, client.query(query).assertSuccess())
        coordState.value = coordState.value.copy(catalog = catalog)
        runCurrent()
        assertEquals(catalog, client.query(query).assertSuccess())
        coordState.value = coordState.value.copy(catalog = catalog.copy(refreshing = true), refreshing = true)
        runCurrent()
        assertEquals(catalog.copy(refreshing = true), client.query(query).assertSuccess())
        coordState.value = coordState.value.copy(connected = false, refreshing = false, catalog = catalog.copy(refreshing = false, refreshError = "Refresh interrupted"))
        runCurrent()
        assertEquals(catalog.copy(refreshError = "Refresh interrupted"), client.query(query).assertSuccess())
        coVerify(exactly = 1) { coordinator.queryCatalog(context, query) }
        val changed = catalog.copy(models = listOf(model.copy(modelId = "second")))
        coordState.value = coordState.value.copy(connected = true, catalog = changed, catalogVersion = 2L)
        runCurrent()
        coEvery { coordinator.queryCatalog(context, query) } returns
            Result.Success(ProviderQueryResult(context, changed, 2L, stale = false))
        assertEquals(changed, client.query(query).assertSuccess())
        coVerify(exactly = 2) { coordinator.queryCatalog(context, query) }
        coordState.value = coordState.value.copy(available = false)
        runCurrent()
    }

    @Test
    fun disconnectStopsRefreshingAndRetainsTheAvailableModels() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        val models = listOf(AvailableModel("provider", "model", "Model"))
        var connected = false
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            every { isConnected() } answers { connected }
            coEvery { connect(any(), any(), any()) } coAnswers { connected = true; Result.Success(Unit) }
            coEvery { disconnect() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { close() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { getCatalog(any()) } returns Result.Success(ProviderCatalog(models = models))
        }
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(ProviderContext()) }
        val coordinator = ProviderSessionCoordinator(testDeviceControl(dispatcher), mockDispatchers(dispatcher), host, sessions, ProjectLock(mockDispatchers()), AppVisibility(mockDispatchers()))
        val client = ProviderModelsClient(coordinator, ProviderModelsStore(coordinator, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        try {
            hostEvents.tryEmit(ProviderHostEvent.Catalog(ProviderCatalog(models = models, refreshing = true)))
            hostEvents.tryEmit(ProviderHostEvent.Disconnected("Disconnected"))
            runCurrent()
            assertEquals(models, currentCatalog(client)?.models)
            assertFalse(currentCatalog(client)!!.refreshing)
            assertEquals("Disconnected", currentCatalog(client)?.refreshError)
            coordinator.getCatalog().assertSuccess()
            runCurrent()
            assertNull(currentCatalog(client)?.refreshError)
        } finally {
            client.close()
            runCurrent()
        }
    }

    @Test
    fun closedAuthenticationIgnoresLatePrompts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow(ProviderCoordinatorState(connected = true))
        val authEvents = MutableSharedFlow<ProviderAuthUpdate>(extraBufferCapacity = 16)
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            every { this@mockk.authEvents } returns authEvents
            coEvery { login(any(), any(), any()) } coAnswers { awaitCancellation() }
        }
        val authentication = ProviderAuthentication(coordinator, mockDispatchers(dispatcher))
        val prompt = AuthPrompt("secret", "Key")
        val signingIn = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { authentication.signIn("provider", "api_key") }
        authEvents.tryEmit(ProviderAuthUpdate.Prompt(prompt))
        runCurrent()
        assertEquals(prompt, (authentication.state.value as ProviderAuthState.Active).prompt)
        signingIn.cancel()
        coordState.value = ProviderCoordinatorState(available = false)
        runCurrent()
        authEvents.tryEmit(ProviderAuthUpdate.Prompt(prompt))
        runCurrent()
        assertEquals(ProviderAuthState.Closed, authentication.state.value)
    }
}
