package com.zoffl.android.bot.settings

import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorCatalog
import com.zoffl.android.bot.stateful.settings.ProviderCoordinatorState
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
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
        models = listOf(old, added, other),
        defaultModel = modelRefOf(old),
    )

    private fun coordinator(state: MutableStateFlow<ProviderCoordinatorState>): ProviderSessionCoordinator = mockk {
        every { this@mockk.state } returns state
    }

    @Test fun waitsForRefreshThenUsesFirstProviderModelAcrossAllScopes() = runTest {
        val coordState = MutableStateFlow<ProviderCoordinatorState>(
            ProviderCoordinatorState.Active(connected = true, content = ProviderCoordinatorCatalog.Loaded(catalog.copy(refreshing = true))),
        )
        val mockCoordinator = coordinator(coordState).apply {
            coEvery { query(ProviderQuery(scope = "all")) } returns Result.Success(catalog)
            coEvery { setDefault(modelRefOf(added)) } coAnswers {
                val updated = catalog.copy(defaultModel = modelRefOf(added))
                coordState.value = ProviderCoordinatorState.Active(connected = true, content = ProviderCoordinatorCatalog.Loaded(updated))
                Result.Success(updated)
            }
        }
        val client = ProviderModelsClient(mockCoordinator, mockDispatchers(StandardTestDispatcher(testScheduler)))
        runCurrent()
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        assertFalse(selection.isCompleted)
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
        coordState.value = ProviderCoordinatorState.Active(connected = true, content = ProviderCoordinatorCatalog.Loaded(catalog))
        runCurrent()
        assertEquals(Result.Success(Unit), selection.await())
        assertEquals(modelRefOf(added), client.state.value.catalog()?.defaultModel)
        coVerify(exactly = 1) { mockCoordinator.query(ProviderQuery(scope = "all")) }
        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
    }

    @Test fun existingValidModelFromProviderIsPreserved() = runTest {
        val coordState = MutableStateFlow<ProviderCoordinatorState>(
            ProviderCoordinatorState.Active(connected = true, content = ProviderCoordinatorCatalog.Loaded(catalog.copy(defaultModel = modelRefOf(other)))),
        )
        val mockCoordinator = coordinator(coordState)
        val client = ProviderModelsClient(mockCoordinator, mockDispatchers(StandardTestDispatcher(testScheduler)))
        runCurrent()
        assertEquals(Result.Success(Unit), client.selectProviderDefault("added"))
        coVerify(exactly = 0) { mockCoordinator.query(any()) }
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
    }

    @Test fun missingCompatibleModelsAndPersistenceFailuresAreReturned() = runTest {
        val initial = catalog.copy(models = listOf(old))
        val coordState = MutableStateFlow<ProviderCoordinatorState>(
            ProviderCoordinatorState.Active(connected = true, content = ProviderCoordinatorCatalog.Loaded(initial)),
        )
        val mockCoordinator = coordinator(coordState).apply {
            coEvery { query(any()) } returns Result.Success(initial)
        }
        val client = ProviderModelsClient(mockCoordinator, mockDispatchers(StandardTestDispatcher(testScheduler)))
        runCurrent()
        assertEquals(Result.Failure(UiText.Resource(R.string.provider_editor_error_no_image_models)), client.selectProviderDefault("added"))
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
        coordState.value = ProviderCoordinatorState.Active(connected = true, content = ProviderCoordinatorCatalog.Loaded(catalog))
        runCurrent()
        coEvery { mockCoordinator.query(any()) } returns Result.Success(catalog)
        coEvery { mockCoordinator.setDefault(modelRefOf(added)) } returns Result.Failure("Disk full")
        assertEquals(Result.Failure(UiText.Literal("Disk full")), client.selectProviderDefault("added"))
        assertEquals(modelRefOf(old), client.state.value.catalog()?.defaultModel)
        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
    }

    @Test fun workerClosureEndsWaitingForRefresh() = runTest {
        val coordState = MutableStateFlow<ProviderCoordinatorState>(
            ProviderCoordinatorState.Active(connected = true, content = ProviderCoordinatorCatalog.Loaded(catalog.copy(refreshing = true))),
        )
        val mockCoordinator = coordinator(coordState)
        val client = ProviderModelsClient(mockCoordinator, mockDispatchers(StandardTestDispatcher(testScheduler)))
        runCurrent()
        val selection = async { client.selectProviderDefault("added") }
        runCurrent()
        coordState.value = ProviderCoordinatorState.Closed
        runCurrent()
        assertTrue(selection.await() is Result.Failure)
        coVerify(exactly = 0) { mockCoordinator.query(any()) }
        coVerify(exactly = 0) { mockCoordinator.setDefault(any()) }
    }
}
