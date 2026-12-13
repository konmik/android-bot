package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultModelViewModelTest {
    @Test fun anEffortPublicationDoesNotReloadOrInterruptModelSearch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val first = AvailableModel("fixture", "first", "First")
            val second = AvailableModel("fixture", "second", "Second")
            val effort = ModelEffort(first.ref, listOf("low", "high"), "low")
            val catalog = ProviderCatalog(
                providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
                models = listOf(first, second),
                defaultModel = first.ref,
                modelEffort = effort,
            )
            val found = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(catalog)
                queryAction = { query -> Result.Success(if (query.modelSearch.isEmpty()) catalog else found.await()) }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            val initial = launch { model.observeModels() }
            runCurrent()
            initial.cancel()

            val search = launch { model.observeModels("Second", "all") }
            runCurrent()
            assertTrue(model.state.value.loading)

            session.state.value = providerFixtureState(catalog.copy(modelEffort = effort.copy(level = "high")))
            runCurrent()
            found.complete(catalog.copy(models = listOf(second)))
            runCurrent()

            assertFalse(model.state.value.loading)
            assertEquals(listOf(second), model.state.value.catalog?.models)
            assertEquals(listOf(ProviderQuery(), ProviderQuery(modelSearch = "Second", scope = "all")), session.queries)
            search.cancel()
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
