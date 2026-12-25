package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ProviderAuthUpdate
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostEvent
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.settings.ProviderAuthEvent
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorState
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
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
    @Test
    fun aQueryReplyFromBeforeACatalogueRefreshCannotBeReusedAsCurrentRows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = ProviderContext(cwd = "/projects/project")
        val query = ProviderQuery(modelSearch = "model")
        val previous = ProviderCatalog(models = listOf(AvailableModel("provider", "old", "Old")))
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "new", "New")))
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        var connected = false
        var calls = 0
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            every { isConnected() } answers { connected }
            coEvery { connect(any(), any(), any()) } coAnswers { connected = true; Result.Success(Unit) }
            coEvery { disconnect() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { close() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { queryCatalog(context, query) } coAnswers {
                calls++
                if (calls == 1) {
                    hostEvents.tryEmit(ProviderHostEvent.Catalog(refreshed))
                    runCurrent()
                    Result.Success(previous)
                } else {
                    Result.Success(refreshed)
                }
            }
        }
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(context) }
        val coordinator = ProviderSessionCoordinator(testDeviceControl(dispatcher), mockDispatchers(dispatcher), host, sessions, ProjectLock(mockDispatchers()), AppVisibility(mockDispatchers()))
        val client = ProviderModelsClient(coordinator)
        try {
            hostEvents.tryEmit(ProviderHostEvent.Catalog(previous))
            runCurrent()
            assertEquals(previous, client.query(query).assertSuccess())
            assertEquals(refreshed, client.state.value.catalog())
            assertEquals(refreshed, client.query(query).assertSuccess())
            assertEquals(refreshed, client.query(query).assertSuccess())
            assertEquals(2, calls)
        } finally {
            client.close()
            runCurrent()
        }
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
        val client = ProviderModelsClient(coordinator)
        try {
            coordinator.getCatalog().assertSuccess()
            runCurrent()
            assertEquals(current, client.state.value.catalog())
            val stale = async { coordinator.getCatalog() }
            runCurrent()
            connected = false
            hostEvents.tryEmit(ProviderHostEvent.Disconnected("replaced"))
            runCurrent()
            staleReply.complete(Unit)
            stale.await().assertFailure()
            runCurrent()
            assertEquals(current, client.state.value.catalog())
            coordinator.getCatalog().assertSuccess()
            runCurrent()
            assertEquals(updated, client.state.value.catalog())
        } finally {
            client.close()
            runCurrent()
        }
    }

    @Test
    fun cachedQueriesFollowRefreshStatusButAreInvalidatedByChangedModels() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = ProviderContext()
        val query = ProviderQuery(modelSearch = "first")
        val model = AvailableModel("provider", "first", "First")
        val catalog = ProviderCatalog(models = listOf(model))
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        var connected = false
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            every { isConnected() } answers { connected }
            coEvery { connect(any(), any(), any()) } coAnswers { connected = true; Result.Success(Unit) }
            coEvery { disconnect() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { close() } coAnswers { connected = false; Result.Success(Unit) }
            coEvery { queryCatalog(context, query) } returns Result.Success(catalog)
        }
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(context) }
        val coordinator = ProviderSessionCoordinator(testDeviceControl(dispatcher), mockDispatchers(dispatcher), host, sessions, ProjectLock(mockDispatchers()), AppVisibility(mockDispatchers()))
        val client = ProviderModelsClient(coordinator)
        try {
            hostEvents.tryEmit(ProviderHostEvent.Catalog(catalog))
            runCurrent()
            assertEquals(catalog, client.query(query).assertSuccess())
            hostEvents.tryEmit(ProviderHostEvent.Catalog(catalog))
            runCurrent()
            assertEquals(catalog, client.query(query).assertSuccess())
            hostEvents.tryEmit(ProviderHostEvent.Catalog(catalog.copy(refreshing = true)))
            runCurrent()
            assertEquals(catalog.copy(refreshing = true), client.query(query).assertSuccess())
            connected = false
            hostEvents.tryEmit(ProviderHostEvent.Disconnected("Refresh interrupted"))
            runCurrent()
            assertEquals(catalog.copy(refreshError = "Refresh interrupted"), client.query(query).assertSuccess())
            coVerify(exactly = 1) { host.queryCatalog(context, query) }
            val changed = catalog.copy(models = listOf(model.copy(modelId = "second")))
            hostEvents.tryEmit(ProviderHostEvent.Catalog(changed))
            runCurrent()
            coEvery { host.queryCatalog(context, query) } returns Result.Success(changed)
            assertEquals(changed, client.query(query).assertSuccess())
            coVerify(exactly = 2) { host.queryCatalog(context, query) }
        } finally {
            client.close()
            runCurrent()
        }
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
        val client = ProviderModelsClient(coordinator)
        try {
            hostEvents.tryEmit(ProviderHostEvent.Catalog(ProviderCatalog(models = models, refreshing = true)))
            hostEvents.tryEmit(ProviderHostEvent.Disconnected("Disconnected"))
            runCurrent()
            assertEquals(models, client.state.value.catalog()?.models)
            assertFalse(client.state.value.catalog()!!.refreshing)
            assertEquals("Disconnected", client.state.value.catalog()?.refreshError)
            coordinator.getCatalog().assertSuccess()
            runCurrent()
            assertNull(client.state.value.catalog()?.refreshError)
        } finally {
            client.close()
            runCurrent()
        }
    }

    @Test
    fun closedAuthenticationIgnoresLatePrompts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordState = MutableStateFlow<ProviderCoordinatorState>(ProviderCoordinatorState.Active(connected = true))
        val authEvents = MutableSharedFlow<ProviderAuthEvent>(extraBufferCapacity = 16)
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            every { this@mockk.authEvents } returns authEvents
            coEvery { login(any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        }
        val authentication = ProviderAuthentication(coordinator, mockDispatchers(dispatcher))
        val prompt = AuthPrompt.Input(AuthInputKind.Secret, "Key")
        val signingIn = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            authentication.signIn("provider", "api_key", sessionToken = "session-1")
        }
        authEvents.tryEmit(ProviderAuthEvent("session-1", ProviderAuthUpdate.Prompt("p1", prompt)))
        runCurrent()
        assertEquals(prompt, (authentication.state.value as ProviderAuthState.Active).activePrompt?.prompt)
        signingIn.cancel()
        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
        authEvents.tryEmit(ProviderAuthEvent("session-1", ProviderAuthUpdate.Prompt("p1", prompt)))
        runCurrent()
        assertEquals(ProviderAuthState.Closed, authentication.state.value)
    }
}
