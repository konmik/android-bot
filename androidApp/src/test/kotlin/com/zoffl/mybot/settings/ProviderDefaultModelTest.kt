package com.zoffl.mybot.settings

import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderCoordinatorState
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderModelsStore
import com.zoffl.mybot.stateful.settings.ProviderQueryResult
import com.zoffl.mybot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderDefaultModelTest {
    private val old = AvailableModel("old", "current", "Current")
    private val added = AvailableModel("added", "first", "First")
    private val other = AvailableModel("added", "second", "Second")
    private val catalog = ProviderCatalog(
        providers = listOf(ModelProvider("old", "Old", true, emptyList(), null), ModelProvider("added", "Added", true, emptyList(), null)),
        models = listOf(old, added, other), defaultModel = modelRefOf(old),
    )

    private fun coordinator(state: MutableStateFlow<ProviderCoordinatorState>): ProviderSessionCoordinator = mockk {
        every { this@mockk.state } returns state
        coEvery { resolveContext() } returns Result.Success(ProviderContext())
    }

    private fun currentCatalog(client: ProviderModelsClient): ProviderCatalog? = when (val current = client.state.value) {
        is Readiness.Ready -> current.state.catalog
        is Readiness.Partial -> current.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }

    @Test fun waitsForRefreshThenUsesFirstProviderModelAcrossAllScopes() = runTest {
        val coordState = MutableStateFlow(ProviderCoordinatorState(connected = true, catalog = catalog.copy(refreshing = true), catalogVersion = 1L))
        val mockCoordinator = coordinator(coordState).apply {
            coEvery { queryCatalog(any(), ProviderQuery(scope = "all")) } answers {
                Result.Success(ProviderQueryResult(firstArg(), catalog, coordState.value.catalogVersion, stale = false))
            }
            coEvery { setDefault(modelRefOf(added)) } coAnswers {
                val updated = catalog.copy(defaultModel = modelRefOf(added))
                coordState.value = coordState.value.copy(catalog = updated, catalogVersion = coordState.value.catalogVersion + 1)
                Result.Success(updated)
            }
        }
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val client = ProviderModelsClient(mockCoordinator, ProviderModelsStore(mockCoordinator, dispatchers), dispatchers)
        runCurrent()
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        assertFalse(selection.isCompleted)
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
        coordState.value = coordState.value.copy(catalog = catalog, catalogVersion = 2L)
        runCurrent()
        assertEquals(Result.Success(Unit), selection.await())
        assertEquals(modelRefOf(added), currentCatalog(client)?.defaultModel)
        coVerify(exactly = 1) { mockCoordinator.queryCatalog(any(), ProviderQuery(scope = "all")) }
        coordState.value = coordState.value.copy(available = false)
        runCurrent()
    }

    @Test fun existingValidModelFromProviderIsPreserved() = runTest {
        val coordState = MutableStateFlow(ProviderCoordinatorState(connected = true, catalog = catalog.copy(defaultModel = modelRefOf(other)), catalogVersion = 1L))
        val mockCoordinator = coordinator(coordState)
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val client = ProviderModelsClient(mockCoordinator, ProviderModelsStore(mockCoordinator, dispatchers), dispatchers)
        runCurrent()
        assertEquals(Result.Success(Unit), client.selectProviderDefault("added"))
        coVerify(exactly = 0) { mockCoordinator.queryCatalog(any(), any()) }
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
        coordState.value = coordState.value.copy(available = false)
        runCurrent()
    }

    @Test fun missingCompatibleModelsAndPersistenceFailuresAreReturned() = runTest {
        val initial = catalog.copy(models = listOf(old))
        val coordState = MutableStateFlow(ProviderCoordinatorState(connected = true, catalog = initial, catalogVersion = 1L))
        val mockCoordinator = coordinator(coordState).apply {
            coEvery { queryCatalog(any(), any()) } answers {
                Result.Success(ProviderQueryResult(firstArg(), initial, coordState.value.catalogVersion, stale = false))
            }
        }
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val client = ProviderModelsClient(mockCoordinator, ProviderModelsStore(mockCoordinator, dispatchers), dispatchers)
        runCurrent()
        assertTrue(client.selectProviderDefault("added") is Result.Failure)
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
        coordState.value = coordState.value.copy(catalog = catalog, catalogVersion = 2L)
        runCurrent()
        coEvery { mockCoordinator.queryCatalog(any(), any()) } answers {
            Result.Success(ProviderQueryResult(firstArg(), catalog, coordState.value.catalogVersion, stale = false))
        }
        coEvery { mockCoordinator.setDefault(modelRefOf(added)) } returns Result.Failure("Disk full")
        assertEquals(Result.Failure("Disk full"), client.selectProviderDefault("added"))
        assertEquals(modelRefOf(old), currentCatalog(client)?.defaultModel)
        coordState.value = coordState.value.copy(available = false)
        runCurrent()
    }

    @Test fun workerClosureEndsWaitingForRefresh() = runTest {
        val coordState = MutableStateFlow(ProviderCoordinatorState(connected = true, catalog = catalog.copy(refreshing = true), catalogVersion = 1L))
        val mockCoordinator = coordinator(coordState)
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val client = ProviderModelsClient(mockCoordinator, ProviderModelsStore(mockCoordinator, dispatchers), dispatchers)
        runCurrent()
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        coordState.value = coordState.value.copy(available = false)
        runCurrent()
        assertTrue(selection.await() is Result.Failure)
        coVerify(exactly = 0) { mockCoordinator.queryCatalog(any(), any()) }
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
    }
}
