package com.zoffl.android.bot.ui.settings

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelEffort
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelChoice
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelUiState
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.android.bot.util.Result
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultModelViewModelTest {
    @Test fun anEffortPublicationDoesNotReloadOrInterruptModelSearch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val first = AvailableModel("fixture", "first", "First")
            val second = AvailableModel("fixture", "second", "Second")
            val effort = ModelEffort(modelRefOf(first), listOf("low", "high"), "low")
            val catalog = ProviderCatalog(
                providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
                models = listOf(first, second),
                defaultModel = modelRefOf(first),
                modelEffort = effort,
            )
            val found = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(catalog)
                queryAction = { query -> Result.Success(if (query.modelSearch.isEmpty()) catalog else found.await()) }
            }
            val model = DefaultModelViewModel(session.mock, mockAppAnalytics())
            store.put("models", model)
            runCurrent()

            model.setSearch("Second")
            runCurrent()
            assertEquals(
                listOf(
                    DefaultModelChoice(modelRefOf(first), "First", selected = true),
                    DefaultModelChoice(modelRefOf(second), "Second", selected = false),
                ),
                assertIs<DefaultModelUiState.Loaded>(model.state.value).models,
            )

            session.state.value = providerFixtureState(catalog.copy(modelEffort = effort.copy(level = "high")))
            runCurrent()
            found.complete(catalog.copy(models = listOf(second)))
            runCurrent()

            assertEquals(
                listOf(DefaultModelChoice(modelRefOf(second), "Second", selected = false)),
                assertIs<DefaultModelUiState.Loaded>(model.state.value).models,
            )
            assertEquals(listOf(ProviderQuery(), ProviderQuery(modelSearch = "Second")), session.queries)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun reloadingStaysTrueWhileInitialRefreshIsRunning() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val emptyCatalog = ProviderCatalog()
            val refreshed = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(emptyCatalog)
                queryAction = { Result.Success(emptyCatalog) }
                refreshAction = { Result.Success(refreshed.await()) }
            }
            val model = DefaultModelViewModel(session.mock, mockAppAnalytics())
            store.put("models", model)
            runCurrent()

            val whileRefreshing = assertIs<DefaultModelUiState.Loaded>(model.state.value)
            assertEquals(emptyList(), whileRefreshing.models)
            assertTrue(whileRefreshing.reloading)

            refreshed.complete(emptyCatalog)
            runCurrent()

            val settled = assertIs<DefaultModelUiState.Loaded>(model.state.value)
            assertEquals(emptyList(), settled.models)
            assertFalse(settled.reloading)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun reloadingStaysTrueWhileProviderStateIsLoadingOrRefreshing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val emptyCatalog = ProviderCatalog()
            val refreshed = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply {
                queryAction = { Result.Success(emptyCatalog) }
                refreshAction = { Result.Success(refreshed.await()) }
            }
            val model = DefaultModelViewModel(session.mock, mockAppAnalytics())
            store.put("models", model)
            runCurrent()

            val whileLoading = assertIs<DefaultModelUiState.Loaded>(model.state.value)
            assertEquals(emptyList(), whileLoading.models)
            assertTrue(whileLoading.reloading)

            refreshed.complete(emptyCatalog)
            runCurrent()

            val settled = assertIs<DefaultModelUiState.Loaded>(model.state.value)
            assertEquals(emptyList(), settled.models)
            assertFalse(settled.reloading)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
