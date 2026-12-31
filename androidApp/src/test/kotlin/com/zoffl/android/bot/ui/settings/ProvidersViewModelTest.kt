package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelEffort
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.ui.settings.providers.ModelEffortUi
import com.zoffl.android.bot.ui.settings.providers.ProvidersUiState
import com.zoffl.android.bot.ui.settings.providers.ProvidersViewModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProvidersViewModelTest {
    private val first = AvailableModel("fixture", "first", "First")
    private val second = AvailableModel("fixture", "second", "Second")
    private val firstEffort = ModelEffort(modelRefOf(first), listOf("low", "high"), "low")
    private val secondEffort = ModelEffort(modelRefOf(second), listOf("medium", "high"), "medium")
    private val initial = ProviderCatalog(
        providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
        models = listOf(first, second),
        defaultModel = modelRefOf(first),
        modelEffort = firstEffort,
    )

    private fun ModelEffortUi?.selectedLevel(): String? = this?.options?.firstOrNull { it.selected }?.level

    @Test fun openingProvidersLoadsOnceAndAFreshEntryCanRecoverAfterFailure() = test { store ->
        var attempts = 0
        val catalog = ProviderCatalog()
        val session = ProviderScenario().apply {
            state.value = Readiness.Partial(ProviderSetupState.Failed(error = UiText.Literal("Startup failed")))
            loadAction = {
                if (++attempts == 1) Result.Failure("Still unavailable") else Result.Success(catalog)
            }
        }
        val firstEntry = ProvidersViewModel(session.mock)
        store.put("providers", firstEntry)
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(ProvidersUiState.Failed(UiText.Literal("Startup failed")), firstEntry.state.value)

        val secondEntry = ProvidersViewModel(session.mock)
        store.put("providers", secondEntry)
        runCurrent()
        assertEquals(2, attempts)
        val loaded = assertIs<ProvidersUiState.Loaded>(secondEntry.state.value)
        assertEquals(UiText.Resource(R.string.providers_no_default_model), loaded.defaultModel.modelName)
        assertNull(loaded.defaultModel.providerName)
        assertTrue(loaded.providers.showEmptyState)
    }

    @Test fun leavingProvidersCancelsItsWaitForTheCatalogue() = test { store ->
        val cancelled = CompletableDeferred<Unit>()
        val session = ProviderScenario().apply {
            loadAction = { try { awaitCancellation() } finally { cancelled.complete(Unit) } }
        }
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        store.clear()
        runCurrent()

        assertTrue(cancelled.isCompleted)
    }

    @Test fun effortSaveRetainsTheCatalogAndPublishesTheSavedLevel() = test { store ->
        val saved = CompletableDeferred<Unit>()
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial) }
        val updated = initial.copy(modelEffort = firstEffort.copy(level = "high"))
        coEvery { session.mock.setModelEffort(modelRefOf(first), "high") } coAnswers {
            saved.await()
            session.state.value = providerFixtureState(updated)
            Result.Success(Unit)
        }
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        model.selectEffort(modelRefOf(first), "high")
        runCurrent()
        val whileSaving = assertIs<ProvidersUiState.Loaded>(model.state.value)
        assertEquals(UiText.Literal("First"), whileSaving.defaultModel.modelName)
        assertEquals("low", whileSaving.defaultModel.effort.selectedLevel())
        assertFalse(whileSaving.defaultModel.effort!!.enabled)

        saved.complete(Unit)
        runCurrent()
        val afterSave = assertIs<ProvidersUiState.Loaded>(model.state.value)
        assertEquals("high", afterSave.defaultModel.effort.selectedLevel())
        assertTrue(afterSave.defaultModel.effort!!.enabled)
        assertNull(afterSave.defaultModel.effortError)

        coVerify(exactly = 1) { assertNotNull(session.mock.setModelEffort(modelRefOf(first), "high")) }
        assertTrue(session.queries.isEmpty())
    }

    @Test fun aFailedEffortSaveReturnsTheErrorAndKeepsTheSavedLevel() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial) }
        coEvery { session.mock.setModelEffort(modelRefOf(first), "high") } returns Result.Failure("Save failed")
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        model.selectEffort(modelRefOf(first), "high")
        runCurrent()
        val afterFailure = assertIs<ProvidersUiState.Loaded>(model.state.value)
        assertEquals("low", afterFailure.defaultModel.effort.selectedLevel())
        assertEquals("Save failed", afterFailure.defaultModel.effortError)
        assertTrue(afterFailure.defaultModel.effort!!.enabled)
        assertTrue(session.queries.isEmpty())
    }

    @Test fun switchingDefaultUpdatesProjectedEffortAndAllowsSavingNewLevel() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial) }
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        session.state.value = providerFixtureState(initial.copy(defaultModel = modelRefOf(second), modelEffort = secondEffort))
        runCurrent()
        assertEquals("medium", assertIs<ProvidersUiState.Loaded>(model.state.value).defaultModel.effort.selectedLevel())

        val updated = secondEffort.copy(level = "high")
        coEvery { session.mock.setModelEffort(modelRefOf(second), "high") } coAnswers {
            session.state.value = providerFixtureState(initial.copy(defaultModel = modelRefOf(second), modelEffort = updated))
            Result.Success(Unit)
        }
        model.selectEffort(modelRefOf(second), "high")
        runCurrent()
        assertEquals("high", assertIs<ProvidersUiState.Loaded>(model.state.value).defaultModel.effort.selectedLevel())
        coVerify(exactly = 1) { assertNotNull(session.mock.setModelEffort(modelRefOf(second), "high")) }
    }

    @Test fun unavailableOrRefreshingCatalogProjectsLoadingOrNoEffort() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial) }
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        session.state.value = Readiness.NotSetUp
        runCurrent()
        assertEquals(ProvidersUiState.Loading, model.state.value)

        session.state.value = providerFixtureState(initial.copy(modelEffort = firstEffort.copy(supportedLevels = emptyList())))
        runCurrent()
        assertNull(assertIs<ProvidersUiState.Loaded>(model.state.value).defaultModel.effort)

        session.state.value = providerFixtureState(initial.copy(refreshing = true))
        runCurrent()
        model.selectEffort(modelRefOf(first), "high")
        runCurrent()
        val refreshing = assertIs<ProvidersUiState.Loaded>(model.state.value)
        assertEquals("low", refreshing.defaultModel.effort.selectedLevel())
        assertFalse(refreshing.defaultModel.enabled)
        assertFalse(refreshing.defaultModel.effort!!.enabled)
        assertTrue(refreshing.providers.refreshing)
        assertFalse(refreshing.providers.addEnabled)
        coVerify(exactly = 0) { session.mock.setModelEffort(any(), any()) }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
