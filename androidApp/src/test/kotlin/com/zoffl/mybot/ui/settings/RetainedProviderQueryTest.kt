package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.fixtureProviderSelection
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelUiState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.providers.ProvidersUiState
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionContent
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionRow
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class RetainedProviderQueryTest {
    private val provider = ModelProvider("test", "Test", false, listOf(ProviderMethod("api_key", "API key", "", true)), null)

    @Test
    fun thrownQueriesShowAnErrorAndLaterQueriesCanSucceed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var failure: Exception? = IllegalStateException()
            val catalog = ProviderCatalog(providers = listOf(provider), providerMatches = listOf("test"), scope = "all")
            val session = ProviderScenario().apply {
                refreshAction = { Result.Success(catalog) }
                queryAction = { failure?.let { throw it }; Result.Success(catalog) }
            }
            val models = DefaultModelViewModel(session.mock)
            val providers = fixtureProviderSelection(session.mock)
            store.put("models", models)
            store.put("providers", providers)
            runCurrent()
            assertEquals(UiText.Resource(R.string.default_model_error_load), assertIs<DefaultModelUiState.Failed>(models.state.value).error)
            assertEquals(UiText.Resource(R.string.provider_selection_error_load), assertIs<ProviderSelectionContent.Failed>(providers.state.value.content).error)

            failure = IllegalStateException("Catalogue unavailable")
            models.query("next")
            providers.setSearch("account")
            runCurrent()
            assertEquals(UiText.Literal("Catalogue unavailable"), assertIs<DefaultModelUiState.Failed>(models.state.value).error)
            assertEquals(UiText.Literal("Catalogue unavailable"), assertIs<ProviderSelectionContent.Failed>(providers.state.value.content).error)

            failure = null
            models.query("")
            providers.setSearch("")
            runCurrent()
            val loadedModels = assertIs<DefaultModelUiState.Loaded>(models.state.value)
            val loadedProviders = assertIs<ProviderSelectionContent.Loaded>(providers.state.value.content)
            assertEquals(catalog, loadedModels.catalog)
            assertEquals(listOf(ProviderSelectionRow("test", "Test", null)), loadedProviders.providers)
            assertNull(loadedModels.error)
            assertNull(loadedProviders.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aCanonicalPublicationBeforeQueryCompletionDiscardsItsObsoleteRowsAndReloadsOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val first = AvailableModel("test", "first", "First")
            val second = AvailableModel("test", "second", "Second")
            val initial = ProviderCatalog(
                providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(first, second),
                defaultModel = modelRefOf(first),
            )
            val canonical = initial.copy(defaultModel = modelRefOf(second))
            val currentRows = canonical.copy(models = listOf(second))
            var matchQueries = 0
            val session = ProviderScenario()
            session.state.value = providerFixtureState(initial)
            session.queryAction = { query ->
                if (query.modelSearch == "match") {
                    if (++matchQueries == 1) {
                        session.state.value = providerFixtureState(canonical)
                        Result.Success(initial.copy(models = listOf(first)))
                    } else Result.Success(currentRows)
                } else Result.Success(initial)
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            runCurrent()
            model.query("match")
            runCurrent()
            assertEquals(2, matchQueries)
            val loaded = assertIs<DefaultModelUiState.Loaded>(model.state.value)
            assertEquals(currentRows, loaded.catalog)
            assertNull(loaded.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun twoScreenInstancesKeepTheirOwnSearchAndDoNotCancelEachOther() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val pending = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(ProviderCatalog())
                queryAction = { query -> Result.Success(if (query.modelSearch == "second") pending.await() else ProviderCatalog()) }
            }
            val first = DefaultModelViewModel(session.mock)
            val second = DefaultModelViewModel(session.mock)
            store.put("first", first); store.put("second", second)
            runCurrent()
            session.queries.clear()
            val secondJob = launch { second.query("second", "scoped") }
            val firstJob = launch { first.query("first", "all") }
            runCurrent()
            assertFalse(secondJob.isCompleted)
            pending.complete(ProviderCatalog(scope = "scoped"))
            runCurrent()
            assertEquals("scoped", assertIs<DefaultModelUiState.Loaded>(second.state.value).catalog.scope)
            assertEquals(
                listOf(ProviderQuery(modelSearch = "second", scope = "scoped"), ProviderQuery(modelSearch = "first", scope = "all")),
                session.queries,
            )
            firstJob.cancel()
            secondJob.cancel()
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun providerPickerLoadsOnRequestAndWhenTheSearchChanges() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val catalog = ProviderCatalog(providers = listOf(provider), providerMatches = listOf("test"))
            val session = ProviderScenario().apply { queryAction = { Result.Success(catalog) } }
            val model = fixtureProviderSelection(session.mock)
            store.put("picker", model)
            runCurrent()
            assertEquals(listOf(ProviderQuery()), session.queries)
            assertEquals(listOf(ProviderSelectionRow("test", "Test", null)), assertIs<ProviderSelectionContent.Loaded>(model.state.value.content).providers)
            model.setSearch("account")
            runCurrent()
            assertEquals(listOf(ProviderQuery(), ProviderQuery(providerSearch = "account")), session.queries)
            assertEquals(listOf(ProviderSelectionRow("test", "Test", null)), assertIs<ProviderSelectionContent.Loaded>(model.state.value.content).providers)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun cancellingPickerLoadCancelsItsPendingQuery() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var cancelled = false
            val session = ProviderScenario().apply {
                queryAction = { query ->
                    if (query.providerSearch == "wait") try { awaitCancellation() } finally { cancelled = true }
                    else Result.Success(ProviderCatalog())
                }
            }
            val model = fixtureProviderSelection(session.mock)
            store.put("picker", model)
            runCurrent()
            model.setSearch("wait")
            runCurrent()
            assertFalse(cancelled)
            model.setSearch("next")
            runCurrent()
            assertTrue(cancelled)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aCanonicalChangeStartsItsReplacementBeforeTheOldReadFinishes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val old = CompletableDeferred<Result<ProviderCatalog, String>>()
            val next = CompletableDeferred<ProviderCatalog>()
            var requests = 0
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(ProviderCatalog(scope = "all"))
                queryAction = {
                    if (requests++ == 0) withContext(NonCancellable) { old.await() }
                    else Result.Success(next.await())
                }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            try {
                runCurrent()
                assertEquals(1, session.queries.size)
                session.state.value = providerFixtureState(ProviderCatalog(scope = "scoped"))
                runCurrent()
                assertEquals(2, session.queries.size)
                assertFalse(old.isCompleted)
                next.complete(ProviderCatalog(scope = "scoped"))
                runCurrent()
                assertEquals("scoped", assertIs<DefaultModelUiState.Loaded>(model.state.value).catalog.scope)
                old.complete(Result.Failure("obsolete"))
                runCurrent()
                val loaded = assertIs<DefaultModelUiState.Loaded>(model.state.value)
                assertEquals("scoped", loaded.catalog.scope)
                assertNull(loaded.error)
            } finally {
                old.complete(Result.Failure("obsolete"))
                next.complete(ProviderCatalog(scope = "scoped"))
            }
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aLateCancelledQueryCannotReplaceTheNewQueryOrClearItsLoadingState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val old = CompletableDeferred<ProviderCatalog>()
            val next = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(ProviderCatalog())
                queryAction = { query ->
                    when (query.modelSearch) {
                        "old" -> withContext(NonCancellable) { Result.Success(old.await()) }
                        "new" -> Result.Success(next.await())
                        else -> Result.Success(ProviderCatalog())
                    }
                }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            runCurrent()
            session.queries.clear()
            val first = launch { model.query("old") }
            runCurrent()
            first.cancel()
            val second = launch { model.query("new") }
            runCurrent()
            assertEquals(2, session.queries.size)
            old.complete(ProviderCatalog(scope = "stale"))
            runCurrent()
            assertEquals("all", assertIs<DefaultModelUiState.Loaded>(model.state.value).catalog.scope)
            next.complete(ProviderCatalog(scope = "scoped"))
            runCurrent()
            assertEquals("scoped", assertIs<DefaultModelUiState.Loaded>(model.state.value).catalog.scope)
            second.cancel()
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun providerListReadsSharedStateWithoutOpeningAProvider() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val service = ProviderScenario()
            val model = ProvidersViewModel(service.mock)
            store.put("providers", model)
            val fresh = ProviderCatalog(scope = "scoped")
            service.state.value = providerFixtureState(fresh); runCurrent()
            assertIs<ProvidersUiState.Loaded>(model.state.value)
            service.state.value = Readiness.Partial(ProviderSetupState.Failed(error = UiText.Literal("Disconnected"))); runCurrent()
            assertEquals(ProvidersUiState.Failed(UiText.Literal("Disconnected")), model.state.value)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun successfulSharedPublicationRecoversProviderDisplayAndReadiness() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val service = ProviderScenario()
            service.state.value = Readiness.Partial(ProviderSetupState.Failed(error = UiText.Literal("Startup failed")))
            val choice = AvailableModel("test", "model", "Model")
            val catalog = ProviderCatalog(
                providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(choice),
                defaultModel = modelRefOf(choice),
            )
            val model = ProvidersViewModel(service.mock)
            store.put("providers", model)
            service.state.value = providerFixtureState(catalog); runCurrent()
            assertIs<Readiness.Ready<ProviderSessionState>>(service.state.value)
            val loaded = assertIs<ProvidersUiState.Loaded>(model.state.value)
            assertEquals(UiText.Literal("Model"), loaded.defaultModel.modelName)
            assertEquals("Test", loaded.defaultModel.providerName)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aCancelledProviderQueryCannotReplaceTheCurrentSearch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val old = CompletableDeferred<Result<ProviderCatalog, String>>()
            val next = CompletableDeferred<Result<ProviderCatalog, String>>()
            val session = ProviderScenario().apply {
                queryAction = { query ->
                    when (query.providerSearch) {
                        "old" -> withContext(NonCancellable) { old.await() }
                        "current" -> next.await()
                        else -> Result.Success(ProviderCatalog())
                    }
                }
            }
            val model = fixtureProviderSelection(session.mock)
            store.put("screen", model)
            runCurrent()
            model.setSearch("old")
            runCurrent()
            model.setSearch("current")
            runCurrent()
            old.complete(Result.Failure("Old request failed"))
            runCurrent()
            val inFlight = assertIs<ProviderSelectionContent.Loaded>(model.state.value.content)
            assertTrue(inFlight.searching)
            assertNull(inFlight.error)
            val current = ProviderCatalog(providers = listOf(provider), providerMatches = listOf("test"))
            next.complete(Result.Success(current))
            runCurrent()
            val loaded = assertIs<ProviderSelectionContent.Loaded>(model.state.value.content)
            assertEquals(listOf(ProviderSelectionRow("test", "Test", null)), loaded.providers)
            assertFalse(loaded.searching)
            assertNull(loaded.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun selectReturnsFailureAndAllowsRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val first = AvailableModel("test", "first", "First")
            val second = AvailableModel("test", "second", "Second")
            val catalog = ProviderCatalog(
                providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(first, second),
                defaultModel = modelRefOf(first),
            )
            var attempts = 0
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(catalog)
                saveAction = { selected ->
                    if (++attempts == 1) Result.Failure("Save failed")
                    else Result.Success(catalog.copy(defaultModel = selected))
                }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            assertEquals("Save failed", model.select(modelRefOf(second)).assertFailure())
            model.select(modelRefOf(second)).assertSuccess()
            assertEquals(2, attempts)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
}
