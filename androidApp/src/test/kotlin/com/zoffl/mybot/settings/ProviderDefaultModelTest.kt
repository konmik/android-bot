package com.zoffl.mybot.settings

import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderCatalogCommands
import com.zoffl.mybot.stateful.settings.ProviderCatalogRepository
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderWorker
import com.zoffl.mybot.stateful.settings.ProviderWorkState
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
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

    @Test fun waitsForRefreshThenUsesFirstProviderModelAcrossAllScopes() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog.copy(refreshing = true)) }
        val work = MutableStateFlow(ProviderWorkState())
        val worker = mockk<ProviderWorker> { every { state } returns work }
        val commands = mockk<ProviderCatalogCommands> {
            coEvery { query(ProviderQuery(scope = "all")) } returns Result.Success(catalog)
            coEvery { setDefault(added.ref) } coAnswers { repository.publish(catalog.copy(defaultModel = added.ref)); Result.Success(Unit) }
        }
        val client = ProviderModelsClient(repository, worker, commands, StandardTestDispatcher(testScheduler))
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        assertFalse(selection.isCompleted)
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
        repository.publish(catalog)
        runCurrent()
        assertEquals(Result.Success(Unit), selection.await())
        assertEquals(added.ref, repository.state.value.catalog?.defaultModel)
        coVerify(exactly = 1) { assertNotNull(commands.query(ProviderQuery(scope = "all"))) }
        work.value = ProviderWorkState(available = false)
        runCurrent()
    }

    @Test fun existingValidModelFromProviderIsPreserved() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog.copy(defaultModel = other.ref)) }
        val work = MutableStateFlow(ProviderWorkState())
        val worker = mockk<ProviderWorker> { every { state } returns work }
        val commands = mockk<ProviderCatalogCommands>()
        val client = ProviderModelsClient(repository, worker, commands, StandardTestDispatcher(testScheduler))
        assertEquals(Result.Success(Unit), client.selectProviderDefault("added"))
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
        work.value = ProviderWorkState(available = false)
        runCurrent()
    }

    @Test fun missingCompatibleModelsAndPersistenceFailuresAreReturned() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog) }
        val work = MutableStateFlow(ProviderWorkState())
        val worker = mockk<ProviderWorker> { every { state } returns work }
        val commands = mockk<ProviderCatalogCommands> {
            coEvery { query(any()) } returns Result.Success(catalog.copy(models = listOf(old)))
        }
        val client = ProviderModelsClient(repository, worker, commands, StandardTestDispatcher(testScheduler))
        assertTrue(client.selectProviderDefault("added") is Result.Failure)
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
        coEvery { commands.query(any()) } returns Result.Success(catalog)
        coEvery { commands.setDefault(added.ref) } returns Result.Failure("Disk full")
        assertEquals(Result.Failure("Disk full"), client.selectProviderDefault("added"))
        assertEquals(old.ref, repository.state.value.catalog?.defaultModel)
        work.value = ProviderWorkState(available = false)
        runCurrent()
    }

    @Test fun workerClosureEndsWaitingForRefresh() = runTest {
        val repository = ProviderCatalogRepository().apply { publish(catalog.copy(refreshing = true)) }
        val work = MutableStateFlow(ProviderWorkState())
        val worker = mockk<ProviderWorker> { every { state } returns work }
        val commands = mockk<ProviderCatalogCommands>()
        val client = ProviderModelsClient(repository, worker, commands, StandardTestDispatcher(testScheduler))
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        work.value = ProviderWorkState(available = false)
        runCurrent()
        assertTrue(selection.await() is Result.Failure)
        coVerify(exactly = 0) { assertNotNull(commands.setDefault(any())) }
    }
}
