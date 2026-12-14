package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayEvent
import com.zoffl.mybot.gateway.settings.ProviderGatewayReply
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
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

    private fun mockGateway(events: MutableSharedFlow<ProviderGatewayEvent>): ProviderGateway = mockk {
        every { this@mockk.events } returns events
        every { eventSequence() } returns 0L
    }

    @Test fun waitsForRefreshThenUsesFirstProviderModelAcrossAllScopes() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog.copy(refreshing = true)) }
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        val commands = mockk<ProviderCatalogCommands> {
            coEvery { query(ProviderQuery(scope = "all")) } returns Result.Success(catalog)
            coEvery { setDefault(added.ref) } coAnswers {
                val updated = catalog.copy(defaultModel = added.ref)
                repository.publish(updated)
                Result.Success(ProviderGatewayReply("source", ProviderContext(), updated, stale = false))
            }
        }
        val client = ProviderModelsClient(repository, mockGateway(events), commands, StandardTestDispatcher(testScheduler))
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        assertFalse(selection.isCompleted)
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
        repository.publish(catalog)
        runCurrent()
        assertEquals(Result.Success(Unit), selection.await())
        assertEquals(added.ref, repository.state.value.catalog?.defaultModel)
        coVerify(exactly = 1) { assertNotNull(commands.query(ProviderQuery(scope = "all"))) }
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = 1L))
        runCurrent()
    }

    @Test fun existingValidModelFromProviderIsPreserved() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog.copy(defaultModel = other.ref)) }
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        val commands = mockk<ProviderCatalogCommands>()
        val client = ProviderModelsClient(repository, mockGateway(events), commands, StandardTestDispatcher(testScheduler))
        assertEquals(Result.Success(Unit), client.selectProviderDefault("added"))
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = 1L))
        runCurrent()
    }

    @Test fun missingCompatibleModelsAndPersistenceFailuresAreReturned() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog) }
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        val commands = mockk<ProviderCatalogCommands> {
            coEvery { query(any()) } returns Result.Success(catalog.copy(models = listOf(old)))
        }
        val client = ProviderModelsClient(repository, mockGateway(events), commands, StandardTestDispatcher(testScheduler))
        assertTrue(client.selectProviderDefault("added") is Result.Failure)
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
        coEvery { commands.query(any()) } returns Result.Success(catalog)
        coEvery { commands.setDefault(added.ref) } returns Result.Failure("Disk full")
        assertEquals(Result.Failure("Disk full"), client.selectProviderDefault("added"))
        assertEquals(old.ref, repository.state.value.catalog?.defaultModel)
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = 1L))
        runCurrent()
    }

    @Test fun workerClosureEndsWaitingForRefresh() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog.copy(refreshing = true)) }
        val events = MutableSharedFlow<ProviderGatewayEvent>(extraBufferCapacity = 16)
        val commands = mockk<ProviderCatalogCommands>()
        val client = ProviderModelsClient(repository, mockGateway(events), commands, StandardTestDispatcher(testScheduler))
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        events.tryEmit(ProviderGatewayEvent.Work(working = false, available = false, sequence = 1L))
        runCurrent()
        assertTrue(selection.await() is Result.Failure)
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
    }
}
