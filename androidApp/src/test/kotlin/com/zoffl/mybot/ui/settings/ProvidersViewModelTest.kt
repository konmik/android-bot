package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProvidersViewModelTest {
    private val first = AvailableModel("fixture", "first", "First")
    private val second = AvailableModel("fixture", "second", "Second")
    private val firstEffort = ModelEffort(first.ref, listOf("low", "high"), "low")
    private val secondEffort = ModelEffort(second.ref, listOf("medium", "high"), "medium")
    private val initial = ProviderCatalog(
        providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
        models = listOf(first, second), defaultModel = first.ref, modelEffort = firstEffort,
    )

    @Test fun openingProvidersLoadsOnceAndAFreshEntryCanRecoverAfterFailure() = test { store ->
        var attempts = 0
        val catalog = ProviderCatalog()
        val session = ProviderScenario().apply {
            state.value = Readiness.Partial(ProviderSetupState(error = "Startup failed"))
            loadAction = {
                if (++attempts == 1) Result.Failure("Still unavailable") else Result.Success(catalog)
            }
        }
        val firstEntry = ProvidersViewModel(session.mock)
        store.put("providers", firstEntry)
        runCurrent()
        assertEquals(1, attempts)
        assertNull(firstEntry.state.value.catalog)
        assertEquals("Startup failed", firstEntry.state.value.loadError)

        val secondEntry = ProvidersViewModel(session.mock)
        store.put("providers", secondEntry)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(catalog, secondEntry.state.value.catalog)
        assertNull(secondEntry.state.value.loadError)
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
        coEvery { session.mock.setModelEffort(first.ref, "high") } coAnswers {
            saved.await()
            session.state.value = providerFixtureState(updated)
            Result.Success(Unit)
        }
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        model.selectEffort(first.ref, "high")
        model.selectEffort(first.ref, "high")
        runCurrent()
        assertTrue(model.state.value.effortSaving)
        assertFalse(model.state.value.loading)
        assertEquals(initial, model.state.value.catalog)
        assertEquals(firstEffort, model.state.value.effort)

        saved.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.effortSaving)
        assertEquals(updated.modelEffort, model.state.value.effort)

        model.selectEffort(first.ref, "high")
        runCurrent()
        coVerify(exactly = 1) { assertNotNull(session.mock.setModelEffort(first.ref, "high")) }
        assertTrue(session.queries.isEmpty())
    }

    @Test fun aFailedEffortSaveKeepsTheSavedLevelAndBelongsToItsModel() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial) }
        coEvery { session.mock.setModelEffort(first.ref, "high") } returns Result.Failure("Save failed")
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        model.selectEffort(first.ref, "high")
        runCurrent()
        assertFalse(model.state.value.effortSaving)
        assertEquals(firstEffort, model.state.value.effort)
        assertEquals("Save failed", model.state.value.effortError)

        session.state.value = providerFixtureState(initial.copy(defaultModel = second.ref, modelEffort = secondEffort))
        runCurrent()
        assertEquals(secondEffort, model.state.value.effort)
        assertNull(model.state.value.effortError)
        assertTrue(session.queries.isEmpty())
    }

    @Test fun staleOrUnsupportedSelectionsCannotWriteEffort() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial) }
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        model.selectEffort(first.ref, "high")
        session.state.value = providerFixtureState(initial.copy(defaultModel = second.ref))
        runCurrent()
        assertFalse(model.state.value.effortSaving)
        assertNull(model.state.value.effort)

        session.state.value = providerFixtureState(initial.copy(defaultModel = second.ref, modelEffort = secondEffort))
        runCurrent()
        model.selectEffort(first.ref, "high")
        model.selectEffort(second.ref, "low")
        runCurrent()
        coVerify(exactly = 0) { assertNotNull(session.mock.setModelEffort(any(), any())) }

        val updated = secondEffort.copy(level = "high")
        coEvery { session.mock.setModelEffort(second.ref, "high") } coAnswers {
            session.state.value = providerFixtureState(initial.copy(defaultModel = second.ref, modelEffort = updated))
            Result.Success(Unit)
        }
        model.selectEffort(second.ref, "high")
        runCurrent()
        assertEquals(updated, model.state.value.effort)
        coVerify(exactly = 1) { assertNotNull(session.mock.setModelEffort(second.ref, "high")) }
    }

    @Test fun unavailableOrRefreshingCatalogCannotSaveEffort() = test { store ->
        val session = ProviderScenario().apply { state.value = providerFixtureState(initial) }
        val model = ProvidersViewModel(session.mock)
        store.put("providers", model)
        runCurrent()

        session.state.value = Readiness.NotSetUp
        runCurrent()
        assertNull(model.state.value.catalog)
        model.selectEffort(first.ref, "high")

        session.state.value = providerFixtureState(initial.copy(modelEffort = firstEffort.copy(supportedLevels = emptyList())))
        runCurrent()
        assertNull(model.state.value.effort)
        model.selectEffort(first.ref, "high")

        session.state.value = providerFixtureState(initial.copy(refreshing = true))
        runCurrent()
        assertEquals(firstEffort, model.state.value.effort)
        model.selectEffort(first.ref, "high")
        runCurrent()

        assertFalse(model.state.value.effortSaving)
        coVerify(exactly = 0) { assertNotNull(session.mock.setModelEffort(any(), any())) }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
