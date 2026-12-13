package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderGatewayReply
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderDefaultModelTest {
    private val old = AvailableModel("old", "current", "Current")
    private val added = AvailableModel("added", "first", "First")
    private val other = AvailableModel("added", "second", "Second")
    private val catalog = ProviderCatalog(
        providers = listOf(ModelProvider("old", "Old", true, emptyList(), null), ModelProvider("added", "Added", true, emptyList(), null)),
        models = listOf(old, added, other), defaultModel = old.ref,
    )

    private fun gateway(events: MutableSharedFlow<ProviderGatewayEvent>, sequence: () -> Long = { 0L }): ProviderGateway = mockk {
        every { this@mockk.events } returns events
        every { eventSequence() } answers { sequence() }
        coEvery { resolveContext() } returns Result.Success(ProviderContext())
    }

    private fun currentCatalog(client: ProviderModelsClient): ProviderCatalog? = when (val current = client.state.value) {
        is Readiness.Ready -> current.state.catalog
        is Readiness.Partial -> current.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }

    @Test fun waitsForRefreshThenUsesFirstProviderModelAcrossAllScopes() = runTest {
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val mockGateway = gateway(events) { seq }.apply {
            coEvery { execute(ProviderOperation.Query(ProviderQuery(scope = "all")), any(), any()) } returns
                Result.Success(ProviderGatewayReply("source", ProviderContext(), catalog, stale = false))
            coEvery { execute(ProviderOperation.SetDefault(added.ref), any(), any()) } coAnswers {
                val updated = catalog.copy(defaultModel = added.ref)
                events.tryEmit(ProviderGatewayEvent.Catalog("source", updated, ++seq))
                Result.Success(ProviderGatewayReply("source", ProviderContext(), updated, stale = false))
            }
        }
        val client = ProviderModelsClient(mockGateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Catalog("source", catalog.copy(refreshing = true), ++seq))
        runCurrent()
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        assertFalse(selection.isCompleted)
        coVerify(exactly = 0) { assertNotNull(mockGateway.execute(ofType<ProviderOperation.SetDefault>(), any(), any())) }
        events.tryEmit(ProviderGatewayEvent.Catalog("source", catalog, ++seq))
        runCurrent()
        assertEquals(Result.Success(Unit), selection.await())
        assertEquals(added.ref, currentCatalog(client)?.defaultModel)
        coVerify(exactly = 1) { assertNotNull(mockGateway.execute(ProviderOperation.Query(ProviderQuery(scope = "all")), any(), any())) }
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = ++seq))
        runCurrent()
    }

    @Test fun existingValidModelFromProviderIsPreserved() = runTest {
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val mockGateway = gateway(events) { seq }
        val client = ProviderModelsClient(mockGateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Catalog("source", catalog.copy(defaultModel = other.ref), ++seq))
        runCurrent()
        assertEquals(Result.Success(Unit), client.selectProviderDefault("added"))
        coVerify(exactly = 0) { assertNotNull(mockGateway.execute(any(), any(), any())) }
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = ++seq))
        runCurrent()
    }

    @Test fun missingCompatibleModelsAndPersistenceFailuresAreReturned() = runTest {
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val initial = catalog.copy(models = listOf(old))
        val mockGateway = gateway(events) { seq }.apply {
            coEvery { execute(ofType<ProviderOperation.Query>(), any(), any()) } returns
                Result.Success(ProviderGatewayReply("source", ProviderContext(), initial, stale = false))
        }
        val client = ProviderModelsClient(mockGateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Catalog("source", initial, ++seq))
        runCurrent()
        assertTrue(client.selectProviderDefault("added") is Result.Failure)
        coVerify(exactly = 0) { assertNotNull(mockGateway.execute(ofType<ProviderOperation.SetDefault>(), any(), any())) }
        events.tryEmit(ProviderGatewayEvent.Catalog("source", catalog, ++seq))
        runCurrent()
        coEvery { mockGateway.execute(ofType<ProviderOperation.Query>(), any(), any()) } returns
            Result.Success(ProviderGatewayReply("source", ProviderContext(), catalog, stale = false))
        coEvery { mockGateway.execute(ProviderOperation.SetDefault(added.ref), any(), any()) } returns Result.Failure("Disk full")
        assertEquals(Result.Failure("Disk full"), client.selectProviderDefault("added"))
        assertEquals(old.ref, currentCatalog(client)?.defaultModel)
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = ++seq))
        runCurrent()
    }

    @Test fun workerClosureEndsWaitingForRefresh() = runTest {
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        var seq = 0L
        val mockGateway = gateway(events) { seq }
        val client = ProviderModelsClient(mockGateway, StandardTestDispatcher(testScheduler))
        events.tryEmit(ProviderGatewayEvent.Catalog("source", catalog.copy(refreshing = true), ++seq))
        runCurrent()
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = ++seq))
        runCurrent()
        assertTrue(selection.await() is Result.Failure)
        coVerify(exactly = 0) { assertNotNull(mockGateway.execute(any(), any(), any())) }
    }
}
