package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderAuthUpdate
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderGatewayReply
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.receive
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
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
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val context = ProviderContext(sessionId = "project")
        val query = ProviderQuery(modelSearch = "model")
        val previous = ProviderCatalog(models = listOf(AvailableModel("provider", "old", "Old")))
        val refreshed = ProviderCatalog(models = listOf(AvailableModel("provider", "new", "New")))
        var calls = 0
        val gateway = mockk<ProviderGateway> {
            every { this@mockk.events } returns events
            every { eventSequence() } answers { seq }
            coEvery { resolveContext() } returns Result.Success(context)
            coEvery { execute(ProviderOperation.Query(query), context, any()) } coAnswers {
                calls++
                if (calls == 1) {
                    events.tryEmit(ProviderGatewayEvent.Catalog("source", refreshed, ++seq))
                    runCurrent()
                    Result.Success(ProviderGatewayReply("source", context, previous, stale = true))
                } else {
                    Result.Success(ProviderGatewayReply("source", context, refreshed, stale = false))
                }
            }
        }
        val client = ProviderModelsClient(gateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Connected("source", ++seq))
        events.tryEmit(ProviderGatewayEvent.Catalog("source", previous, ++seq))
        runCurrent()
        assertEquals(previous, client.query(query).assertSuccess())
        assertEquals(refreshed, currentCatalog(client))
        assertEquals(refreshed, client.query(query).assertSuccess())
        assertEquals(refreshed, client.query(query).assertSuccess())
        assertEquals(2, calls)
    }

    @Test
    fun replacingTheProviderConnectionRejectsRepliesFromItsPreviousSource() = runTest {
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val current = ProviderCatalog(models = listOf(AvailableModel("provider", "current", "Current")))
        val gateway = mockk<ProviderGateway> {
            every { this@mockk.events } returns events
            every { eventSequence() } answers { seq }
        }
        val client = ProviderModelsClient(gateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Connected("previous", ++seq))
        events.tryEmit(ProviderGatewayEvent.Catalog("previous", current, ++seq))
        events.tryEmit(ProviderGatewayEvent.Connected("replacement", ++seq))
        events.tryEmit(ProviderGatewayEvent.CatalogReply("previous", ProviderCatalog(), ++seq))
        runCurrent()
        assertEquals(current, currentCatalog(client))
        val updated = current.copy(scope = "replacement")
        events.tryEmit(ProviderGatewayEvent.CatalogReply("replacement", updated, ++seq))
        runCurrent()
        assertEquals(updated, currentCatalog(client))
    }

    @Test
    fun cachedQueriesFollowRefreshStatusButAreInvalidatedByChangedModels() = runTest {
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val context = ProviderContext()
        val query = ProviderQuery(modelSearch = "first")
        val model = AvailableModel("provider", "first", "First")
        val catalog = ProviderCatalog(models = listOf(model))
        val gateway = mockk<ProviderGateway> {
            every { this@mockk.events } returns events
            every { eventSequence() } answers { seq }
            coEvery { resolveContext() } returns Result.Success(context)
            coEvery { execute(ProviderOperation.Query(query), context, any()) } returns
                Result.Success(ProviderGatewayReply("source", context, catalog, stale = false))
        }
        val client = ProviderModelsClient(gateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Connected("source", ++seq))
        events.tryEmit(ProviderGatewayEvent.Catalog("source", catalog, ++seq))
        runCurrent()
        assertEquals(catalog, client.query(query).assertSuccess())
        events.tryEmit(ProviderGatewayEvent.CatalogReply("source", catalog, ++seq))
        runCurrent()
        assertEquals(catalog, client.query(query).assertSuccess())
        events.tryEmit(ProviderGatewayEvent.Catalog("source", catalog.copy(refreshing = true), ++seq))
        runCurrent()
        assertEquals(catalog.copy(refreshing = true), client.query(query).assertSuccess())
        events.tryEmit(ProviderGatewayEvent.Disconnected("source", "Refresh interrupted", ++seq))
        runCurrent()
        assertEquals(catalog.copy(refreshError = "Refresh interrupted"), client.query(query).assertSuccess())
        coVerify(exactly = 1) { gateway.execute(ProviderOperation.Query(query), context, any()) }
        val changed = catalog.copy(models = listOf(model.copy(modelId = "second")))
        events.tryEmit(ProviderGatewayEvent.Catalog("source", changed, ++seq))
        runCurrent()
        coEvery { gateway.execute(ProviderOperation.Query(query), context, any()) } returns
            Result.Success(ProviderGatewayReply("source", context, changed, stale = false))
        assertEquals(changed, client.query(query).assertSuccess())
        coVerify(exactly = 2) { gateway.execute(ProviderOperation.Query(query), context, any()) }
    }

    @Test
    fun disconnectStopsRefreshingAndRetainsTheAvailableModels() = runTest {
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val models = listOf(AvailableModel("provider", "model", "Model"))
        val gateway = mockk<ProviderGateway> {
            every { this@mockk.events } returns events
            every { eventSequence() } answers { seq }
        }
        val client = ProviderModelsClient(gateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Connected("first", ++seq))
        events.tryEmit(ProviderGatewayEvent.Catalog("first", ProviderCatalog(models = models, refreshing = true), ++seq))
        events.tryEmit(ProviderGatewayEvent.Disconnected("first", "Disconnected", ++seq))
        runCurrent()
        assertEquals(models, currentCatalog(client)?.models)
        assertFalse(currentCatalog(client)!!.refreshing)
        assertEquals("Disconnected", currentCatalog(client)?.refreshError)
        events.tryEmit(ProviderGatewayEvent.Connected("next", ++seq))
        events.tryEmit(ProviderGatewayEvent.CatalogReply("next", ProviderCatalog(models = models), ++seq))
        runCurrent()
        assertNull(currentCatalog(client)?.refreshError)
    }

    @Test
    fun closedAuthenticationIgnoresLatePrompts() {
        var authentication = ProviderAuthState(running = true)
        val event = ProviderAuthUpdate.Prompt(AuthPrompt("prompt", "secret", "Key"))
        authentication = authentication.receive(event)
        assertEquals("prompt", authentication.prompt?.id)
        authentication = ProviderAuthState()
        authentication = authentication.receive(event)
        assertNull(authentication.prompt)
        assertFalse(authentication.running)
    }
}
