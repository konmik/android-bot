package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultModelViewModelTest {
    private val first = AvailableModel("fixture", "first", "First")
    private val second = AvailableModel("fixture", "second", "Second")
    private val initial = ProviderCatalog(
        providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
        models = listOf(first, second), defaultModel = first.ref,
        modelEffort = ModelEffort(first.ref, listOf("low", "high"), "low"),
    )

    @Test fun effortWritesAndPublicationsUpdateTheSelectionWithoutReloadingModels() = test { store ->
        var catalog = initial
        val source = MutableStateFlow<ProviderState>(provider(catalog))
        val saved = CompletableDeferred<Unit>()
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } coAnswers { Result.Success(catalog) }
            coEvery { setModelEffort(first.ref, "high") } coAnswers {
                saved.await()
                catalog = catalog.copy(modelEffort = catalog.modelEffort!!.copy(level = "high"))
                source.value = provider(catalog)
                Result.Success(Unit)
            }
        }
        val model = DefaultModelViewModel(session)
        store.put("models", model)
        model.resume(); runCurrent()
        assertEquals("all", model.state.value.scope)
        model.selectEffort("high"); runCurrent()
        assertTrue(model.state.value.saving)
        assertFalse(model.state.value.loading)
        saved.complete(Unit); runCurrent()
        assertFalse(model.state.value.saving)
        assertFalse(model.state.value.loading)
        assertEquals("high", model.state.value.catalog?.modelEffort?.level)
        catalog = catalog.copy(modelEffort = ModelEffort(first.ref, listOf("high", "max"), "max"))
        source.value = provider(catalog); runCurrent()
        assertEquals(catalog.modelEffort, model.state.value.catalog?.modelEffort)
        coVerify(exactly = 1) { assertNotNull(session.query(any())) }
    }

    @Test fun aRunningSearchFinishesDuringAnEffortWriteWithoutLosingItsRows() = test { store ->
        var catalog = initial
        val source = MutableStateFlow<ProviderState>(provider(catalog))
        val found = CompletableDeferred<ProviderCatalog>()
        val saved = CompletableDeferred<Unit>()
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } coAnswers {
                if (firstArg<ProviderQuery>().modelSearch.isEmpty()) Result.Success(catalog)
                else Result.Success(found.await())
            }
            coEvery { setModelEffort(first.ref, "high") } coAnswers {
                saved.await()
                catalog = catalog.copy(modelEffort = catalog.modelEffort!!.copy(level = "high"))
                source.value = provider(catalog)
                Result.Success(Unit)
            }
        }
        val model = DefaultModelViewModel(session)
        store.put("models", model)
        model.resume(); runCurrent()
        model.editSearch("Second"); runCurrent()
        model.selectEffort("high"); runCurrent()
        assertTrue(model.state.value.loading)
        found.complete(catalog.copy(models = listOf(second))); runCurrent()
        assertFalse(model.state.value.loading)
        assertTrue(model.state.value.saving)
        assertEquals(listOf(second), model.state.value.catalog?.models)
        saved.complete(Unit); runCurrent()
        assertEquals("Second", model.state.value.search)
        assertEquals(listOf(second), model.state.value.catalog?.models)
        assertEquals("high", model.state.value.catalog?.modelEffort?.level)
        coVerify(exactly = 2) { assertNotNull(session.query(any())) }
    }

    @Test fun aQueryScheduledBeforeAnEffortWriteStillLoadsItsResults() = test { store ->
        var catalog = initial
        val source = MutableStateFlow<ProviderState>(provider(catalog))
        val saved = CompletableDeferred<Unit>()
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } coAnswers { Result.Success(catalog) }
            coEvery { setModelEffort(first.ref, "high") } coAnswers {
                saved.await()
                catalog = catalog.copy(modelEffort = catalog.modelEffort!!.copy(level = "high"))
                source.value = provider(catalog)
                Result.Success(Unit)
            }
        }
        val model = DefaultModelViewModel(session)
        store.put("models", model)
        model.resume()
        model.selectEffort("high")
        runCurrent()
        assertTrue(model.state.value.saving)
        assertFalse(model.state.value.loading)
        assertEquals(initial.models, model.state.value.catalog?.models)
        saved.complete(Unit); runCurrent()
        assertEquals("high", model.state.value.catalog?.modelEffort?.level)
        assertFalse(model.state.value.loading)
        coVerify(exactly = 1) { assertNotNull(session.query(any())) }
    }

    @Test fun aFailedEffortWriteKeepsTheSavedLevelAndErrorWithoutReloading() = test { store ->
        val source = MutableStateFlow<ProviderState>(provider(initial))
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } returns Result.Success(initial)
            coEvery { setModelEffort(first.ref, "high") } returns Result.Failure("Save failed")
        }
        val model = DefaultModelViewModel(session)
        store.put("models", model)
        model.resume(); runCurrent()
        model.selectEffort("high"); runCurrent()
        assertEquals("low", model.state.value.catalog?.modelEffort?.level)
        assertEquals("Save failed", model.state.value.error)
        assertFalse(model.state.value.loading)
        assertFalse(model.state.value.saving)
        coVerify(exactly = 1) { assertNotNull(session.query(any())) }
    }

    @Test fun searchAndScopeEditsDuringAnEffortWriteRunAfterItFinishes() = test { store ->
        var catalog = initial
        val source = MutableStateFlow<ProviderState>(provider(catalog))
        val saved = CompletableDeferred<Unit>()
        val session = mockk<ProviderModelsClient> {
            every { state } returns source
            coEvery { query(any()) } coAnswers {
                val query = firstArg<ProviderQuery>()
                Result.Success(catalog.copy(scope = query.scope ?: "all",
                    models = if (query.modelSearch.isEmpty()) catalog.models else listOf(second)))
            }
            coEvery { setModelEffort(first.ref, "high") } coAnswers {
                saved.await()
                catalog = catalog.copy(modelEffort = catalog.modelEffort!!.copy(level = "high"))
                source.value = provider(catalog)
                Result.Success(Unit)
            }
        }
        val model = DefaultModelViewModel(session)
        store.put("models", model)
        model.resume(); runCurrent()
        model.selectEffort("high"); runCurrent()
        model.editSearch("Second")
        model.query("scoped"); runCurrent()
        coVerify(exactly = 1) { assertNotNull(session.query(any())) }
        saved.complete(Unit); runCurrent()
        assertEquals("Second", model.state.value.search)
        assertEquals("scoped", model.state.value.scope)
        assertEquals(listOf(second), model.state.value.catalog?.models)
        assertEquals("high", model.state.value.catalog?.modelEffort?.level)
        assertFalse(model.state.value.loading)
        coVerify(exactly = 1) { assertNotNull(session.query(ProviderQuery(modelSearch = "Second", scope = "scoped"))) }
    }

    private fun provider(catalog: ProviderCatalog) = Readiness.Ready(ProviderSessionState(catalog, first))

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
