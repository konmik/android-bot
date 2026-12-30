package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.HostCommand
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.gateway.runtime.toJsonObject
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelRef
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
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorState
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderStateTest {
    private fun createCoordinator(
        dispatcher: CoroutineDispatcher,
        host: ProviderHostGateway,
        sessions: ProjectChats,
    ): ProviderSessionCoordinator = ProviderSessionCoordinator(
        testDeviceControl(dispatcher),
        mockDispatchers(dispatcher),
        host,
        sessions,
        ProjectLock(mockDispatchers()),
        AppVisibility(mockDispatchers()),
    )

    private fun createClient(
        coordinator: ProviderSessionCoordinator,
        dispatcher: CoroutineDispatcher,
    ): ProviderModelsClient = ProviderModelsClient(
        coordinator,
        mockDispatchers(io = dispatcher, main = Dispatchers.Unconfined, mainImmediate = Dispatchers.Unconfined),
    )

    private fun responseFrame(id: String, catalog: ProviderCatalog): String = hostEventEnvelope(
        buildJsonObject {
            put("type", "response")
            put("id", id)
            put("success", true)
            put("data", catalog.toWireJson())
        },
    )

    private fun catalogFrame(catalog: ProviderCatalog): String = hostEventEnvelope(
        buildJsonObject {
            put("type", "catalog")
            put("data", catalog.toWireJson())
        },
    )

    private fun fatalFrame(message: String): String = hostEventEnvelope(
        buildJsonObject {
            put("type", "fatal")
            put("error", message)
        },
    )

    @Test
    fun aQueryReplyFromBeforeACatalogueRefreshCannotBeReusedAsCurrentRows() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = ProviderContext(cwd = "/projects/project")
        val query = ProviderQuery(modelSearch = "model")
        val previous = ProviderCatalog(models = listOf(AvailableModel("provider", "old", "Old")))
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "new", "New")))
        val frames = Channel<Result<String, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val key = HostSessionKey(1L)
        var queryCalls = 0
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } returns Result.Success(key)
            every { events(key) } returns frames.receiveAsFlow()
            every { send(key, any()) } answers {
                val frame = secondArg<HostCommand<*>>().toJsonObject()
                if (frame["type"]?.jsonPrimitive?.content == "query_catalog") queryCalls++
                check(commands.trySend(frame).isSuccess)
                Result.Success(Unit)
            }
            every { closeSession(key) } answers { frames.close(); Unit }
            coEvery { awaitClosed(key) } returns Result.Success(Unit)
        }
        val host = ProviderHostGateway(agentHost, mockDispatchers(dispatcher))
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(context) }
        val coordinator = createCoordinator(dispatcher, host, sessions)
        val client = createClient(coordinator, dispatcher)
        try {
            val firstQuery = async { client.query(query) }
            val firstCmd = commands.receive()
            val firstId = firstCmd.getValue("id").jsonPrimitive.content
            check(frames.trySend(Result.Success(catalogFrame(refreshed))).isSuccess)
            runCurrent()
            check(frames.trySend(Result.Success(responseFrame(firstId, previous))).isSuccess)
            assertEquals("Provider catalog changed.", firstQuery.await().assertFailure())
            assertEquals(refreshed, client.state.value.catalog())

            val secondQuery = async { client.query(query) }
            val secondId = commands.receive().getValue("id").jsonPrimitive.content
            check(frames.trySend(Result.Success(responseFrame(secondId, refreshed))).isSuccess)
            assertEquals(refreshed, secondQuery.await().assertSuccess())
            assertEquals(refreshed, client.query(query).assertSuccess())
            assertEquals(2, queryCalls)
        } finally {
            client.close()
            frames.close()
            commands.close()
            runCurrent()
        }
    }

    @Test
    fun replacingTheProviderConnectionRejectsRepliesFromItsPreviousSource() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        val current = ProviderCatalog(models = listOf(AvailableModel("provider", "current", "Current")))
        val updated = current.copy(scope = "replacement")
        var calls = 0
        val staleReply = CompletableDeferred<Unit>()
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            coEvery { connect(any(), any(), any()) } returns Result.Success(true)
            coEvery { disconnect() } returns Result.Success(null)
            coEvery { close() } returns Result.Success(null)
            coEvery { setDefault(any(), any()) } coAnswers {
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
        val coordinator = createCoordinator(dispatcher, host, sessions)
        val client = createClient(coordinator, dispatcher)
        try {
            coordinator.setDefault(ModelRef("provider", "current")).assertSuccess()
            runCurrent()
            assertEquals(current, client.state.value.catalog())
            val stale = async { coordinator.setDefault(ModelRef("provider", "current")) }
            runCurrent()
            hostEvents.tryEmit(ProviderHostEvent.Disconnected("replaced"))
            runCurrent()
            staleReply.complete(Unit)
            stale.await().assertFailure()
            runCurrent()
            assertEquals(current, client.state.value.catalog())
            coordinator.setDefault(ModelRef("provider", "current")).assertSuccess()
            runCurrent()
            assertEquals(updated, client.state.value.catalog())
        } finally {
            client.close()
            runCurrent()
        }
    }

    @Test
    fun staleDisconnectedEventFromPreviousSessionDoesNotDetachCurrentOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val catalog = ProviderCatalog(models = listOf(AvailableModel("provider", "m", "M")))
        val frames1 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val frames2 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val key1 = HostSessionKey(1L)
        val key2 = HostSessionKey(2L)
        var opens = 0
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                if (++opens == 1) Result.Success(key1) else Result.Success(key2)
            }
            every { events(key1) } returns frames1.receiveAsFlow()
            every { events(key2) } returns frames2.receiveAsFlow()
            every { send(any(), any()) } answers {
                check(commands.trySend(secondArg<HostCommand<*>>().toJsonObject()).isSuccess)
                Result.Success(Unit)
            }
            every { closeSession(key1) } returns Unit
            every { closeSession(key2) } answers { frames2.close(); Unit }
            coEvery { awaitClosed(any()) } returns Result.Success(Unit)
        }
        val host = ProviderHostGateway(agentHost, mockDispatchers(dispatcher))
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(ProviderContext()) }
        val coordinator = createCoordinator(dispatcher, host, sessions)
        try {
            val first = async { coordinator.refreshCatalog() }
            val firstId = commands.receive().getValue("id").jsonPrimitive.content
            check(frames1.trySend(Result.Success(responseFrame(firstId, catalog))).isSuccess)
            first.await().assertSuccess()
            check(frames1.trySend(Result.Success(fatalFrame("first dropped"))).isSuccess)
            runCurrent()
            assertFalse((coordinator.state.value as ProviderCoordinatorState.Active).connected)

            val second = async { coordinator.refreshCatalog() }
            val secondId = commands.receive().getValue("id").jsonPrimitive.content
            check(frames2.trySend(Result.Success(responseFrame(secondId, catalog))).isSuccess)
            second.await().assertSuccess()
            assertTrue((coordinator.state.value as ProviderCoordinatorState.Active).connected)

            frames1.close()
            runCurrent()
            assertTrue((coordinator.state.value as ProviderCoordinatorState.Active).connected)
        } finally {
            coordinator.close()
            frames1.close()
            frames2.close()
            commands.close()
            runCurrent()
        }
    }

    @Test
    fun closeSuspendsUntilHostCleanupFinishes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        val releaseClose = CompletableDeferred<Unit>()
        var connected = false
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            coEvery { connect(any(), any(), any()) } coAnswers { connected = true; Result.Success(true) }
            coEvery { disconnect() } coAnswers { connected = false; Result.Success(null) }
            coEvery { close() } coAnswers {
                releaseClose.await()
                connected = false
                Result.Success(null)
            }
            coEvery { getCatalogCoalesced(any()) } returns Result.Success(ProviderCatalog())
        }
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(ProviderContext()) }
        val coordinator = createCoordinator(dispatcher, host, sessions)
        coordinator.load().assertSuccess()
        val closing = async { coordinator.close() }
        runCurrent()
        assertFalse(closing.isCompleted)
        assertEquals(ProviderCoordinatorState.Closed, coordinator.state.value)
        releaseClose.complete(Unit)
        closing.await()
        assertFalse(connected)
    }

    @Test
    fun cachedQueriesFollowRefreshStatusButAreInvalidatedByChangedModels() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = ProviderContext()
        val query = ProviderQuery(modelSearch = "first")
        val model = AvailableModel("provider", "first", "First")
        val catalog = ProviderCatalog(models = listOf(model))
        val frames1 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val frames2 = Channel<Result<String, String>>(Channel.UNLIMITED)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        val key1 = HostSessionKey(1L)
        val key2 = HostSessionKey(2L)
        var opens = 0
        var queryCalls = 0
        val agentHost = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                if (++opens == 1) Result.Success(key1) else Result.Success(key2)
            }
            every { events(key1) } returns frames1.receiveAsFlow()
            every { events(key2) } returns frames2.receiveAsFlow()
            every { send(any(), any()) } answers {
                val frame = secondArg<HostCommand<*>>().toJsonObject()
                if (frame["type"]?.jsonPrimitive?.content == "query_catalog") queryCalls++
                check(commands.trySend(frame).isSuccess)
                Result.Success(Unit)
            }
            every { closeSession(key1) } answers { frames1.close(); Unit }
            every { closeSession(key2) } answers { frames2.close(); Unit }
            coEvery { awaitClosed(any()) } returns Result.Success(Unit)
        }
        val host = ProviderHostGateway(agentHost, mockDispatchers(dispatcher))
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(context) }
        val coordinator = createCoordinator(dispatcher, host, sessions)
        val client = createClient(coordinator, dispatcher)
        try {
            val initial = async { coordinator.load() }
            val initialId = commands.receive().getValue("id").jsonPrimitive.content
            check(frames1.trySend(Result.Success(responseFrame(initialId, catalog))).isSuccess)
            initial.await().assertSuccess()

            val firstQuery = async { client.query(query) }
            val firstId = commands.receive().getValue("id").jsonPrimitive.content
            check(frames1.trySend(Result.Success(responseFrame(firstId, catalog))).isSuccess)
            assertEquals(catalog, firstQuery.await().assertSuccess())

            check(frames1.trySend(Result.Success(catalogFrame(catalog))).isSuccess)
            runCurrent()
            assertEquals(catalog, client.query(query).assertSuccess())

            check(frames1.trySend(Result.Success(catalogFrame(catalog.copy(refreshing = true)))).isSuccess)
            runCurrent()
            assertEquals(catalog.copy(refreshing = true), client.query(query).assertSuccess())

            check(frames1.trySend(Result.Success(fatalFrame("Refresh interrupted"))).isSuccess)
            runCurrent()
            assertEquals(catalog.copy(refreshError = "Refresh interrupted"), client.query(query).assertSuccess())
            assertEquals(1, queryCalls)

            val changed = catalog.copy(models = listOf(model.copy(modelId = "second")))
            val reload = async { coordinator.refreshCatalog() }
            val reloadId = commands.receive().getValue("id").jsonPrimitive.content
            check(frames2.trySend(Result.Success(responseFrame(reloadId, changed))).isSuccess)
            reload.await().assertSuccess()

            val secondQuery = async { client.query(query) }
            val secondId = commands.receive().getValue("id").jsonPrimitive.content
            check(frames2.trySend(Result.Success(responseFrame(secondId, changed))).isSuccess)
            assertEquals(changed, secondQuery.await().assertSuccess())
            assertEquals(2, queryCalls)
        } finally {
            client.close()
            frames1.close()
            frames2.close()
            commands.close()
            runCurrent()
        }
    }

    @Test
    fun disconnectStopsRefreshingAndRetainsTheAvailableModels() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        val models = listOf(AvailableModel("provider", "model", "Model"))
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
            coEvery { connect(any(), any(), any()) } returns Result.Success(true)
            coEvery { disconnect() } returns Result.Success(null)
            coEvery { close() } returns Result.Success(null)
            coEvery { refreshCatalog(any()) } returns Result.Success(ProviderCatalog(models = models))
        }
        val sessions = mockk<ProjectChats> { coEvery { providerContext() } returns Result.Success(ProviderContext()) }
        val coordinator = createCoordinator(dispatcher, host, sessions)
        val client = createClient(coordinator, dispatcher)
        try {
            hostEvents.tryEmit(ProviderHostEvent.Catalog(ProviderCatalog(models = models, refreshing = true)))
            hostEvents.tryEmit(ProviderHostEvent.Disconnected("Disconnected"))
            runCurrent()
            assertEquals(models, client.state.value.catalog()?.models)
            assertFalse(client.state.value.catalog()!!.refreshing)
            assertEquals("Disconnected", client.state.value.catalog()?.refreshError)
            coordinator.refreshCatalog().assertSuccess()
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
        val hostEvents = MutableSharedFlow<ProviderHostEvent>(extraBufferCapacity = 16)
        val host = mockk<ProviderHostGateway> {
            every { events } returns hostEvents
        }
        val coordinator = mockk<ProviderSessionCoordinator> {
            every { state } returns coordState
            coEvery { login(any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        }
        val authentication = ProviderAuthentication(coordinator, host, mockDispatchers(dispatcher))
        val prompt = AuthPrompt.Input(AuthInputKind.Secret, "Key")
        val signingIn = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            authentication.signIn("provider", "api_key", sessionToken = "session-1")
        }
        hostEvents.tryEmit(ProviderHostEvent.Auth("session-1", ProviderAuthUpdate.Prompt("p1", prompt)))
        runCurrent()
        assertEquals(prompt, (authentication.state.value as ProviderAuthState.Active).activePrompt?.prompt)
        signingIn.cancel()
        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
        hostEvents.tryEmit(ProviderHostEvent.Auth("session-1", ProviderAuthUpdate.Prompt("p1", prompt)))
        runCurrent()
        assertEquals(ProviderAuthState.Closed, authentication.state.value)
    }
}
