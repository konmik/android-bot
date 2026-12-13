package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureProviderSelection
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.util.Result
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
import org.junit.Assert.assertNotEquals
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
            val modelJob = launch { models.observeModels() }
            val providerJob = launch { providers.load() }
            runCurrent()
            assertEquals("Could not load model settings.", models.state.value.error)
            assertEquals("Could not load provider settings.", providers.state.value.error)
            assertFalse(models.state.value.loading)
            assertFalse(providers.state.value.loading)
            modelJob.cancel()
            providerJob.cancel()

            failure = IllegalStateException("Catalogue unavailable")
            val modelJob2 = launch { models.observeModels("next") }
            val providerJob2 = launch { providers.load("account") }
            runCurrent()
            assertEquals("Catalogue unavailable", models.state.value.error)
            assertEquals("Catalogue unavailable", providers.state.value.error)
            modelJob2.cancel()
            providerJob2.cancel()

            failure = null
            val modelJob3 = launch { models.observeModels("") }
            val providerJob3 = launch { providers.load("") }
            runCurrent()
            assertEquals(catalog, models.state.value.catalog)
            assertEquals(listOf(provider), providers.state.value.providers)
            assertNull(models.state.value.error)
            assertNull(providers.state.value.error)
            modelJob3.cancel()
            providerJob3.cancel()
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
                defaultModel = first.ref,
            )
            val canonical = initial.copy(defaultModel = second.ref)
            val currentRows = canonical.copy(models = listOf(second))
            val session = ProviderScenario()
            session.state.value = providerFixtureState(initial)
            session.queryAction = {
                if (session.queries.size == 1) {
                    session.state.value = providerFixtureState(canonical)
                    Result.Success(initial.copy(models = listOf(first)))
                } else Result.Success(currentRows)
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            val published = mutableListOf<ProviderCatalog?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                model.state.collect { published.add(it.catalog) }
            }
            val observing = launch { model.observeModels("match") }
            runCurrent()
            assertEquals(listOf(ProviderQuery(modelSearch = "match"), ProviderQuery(modelSearch = "match")), session.queries)
            assertEquals(currentRows, model.state.value.catalog)
            assertFalse(model.state.value.loading)
            assertNull(model.state.value.error)
            observing.cancel()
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
            val secondJob = launch { second.observeModels("second", "scoped") }
            val firstJob = launch { first.observeModels("first", "all") }
            runCurrent()
            assertTrue(second.state.value.loading)
            pending.complete(ProviderCatalog(scope = "scoped"))
            runCurrent()
            assertEquals("scoped", second.state.value.catalog?.scope)
            assertFalse(second.state.value.loading)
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
            model.load()
            assertEquals(listOf(ProviderQuery()), session.queries)
            assertEquals(listOf(provider), model.state.value.providers)
            assertTrue(model.state.value.loaded)
            model.load("account")
            assertEquals(listOf(ProviderQuery(), ProviderQuery(providerSearch = "account")), session.queries)
            assertFalse(model.state.value.loading)
            assertEquals(listOf(provider), model.state.value.providers)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun cancellingPickerLoadCancelsItsPendingQuery() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var cancelled = false
            val session = ProviderScenario().apply {
                queryAction = { try { awaitCancellation() } finally { cancelled = true } }
            }
            val model = fixtureProviderSelection(session.mock)
            store.put("picker", model)
            val loading = launch { model.load() }
            runCurrent()
            assertFalse(cancelled)
            loading.cancel()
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
            val observing = launch { model.observeModels() }
            try {
                runCurrent()
                assertEquals(1, session.queries.size)
                session.state.value = providerFixtureState(ProviderCatalog(scope = "scoped"))
                runCurrent()
                assertEquals(2, session.queries.size)
                assertFalse(old.isCompleted)
                next.complete(ProviderCatalog(scope = "scoped"))
                runCurrent()
                assertEquals("scoped", model.state.value.catalog?.scope)
                assertFalse(model.state.value.loading)
                old.complete(Result.Failure("obsolete"))
                runCurrent()
                assertEquals("scoped", model.state.value.catalog?.scope)
                assertNull(model.state.value.error)
                assertFalse(model.state.value.loading)
            } finally {
                old.complete(Result.Failure("obsolete"))
                next.complete(ProviderCatalog(scope = "scoped"))
                observing.cancel()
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
                    if (query.modelSearch == "old") withContext(NonCancellable) { Result.Success(old.await()) }
                    else Result.Success(next.await())
                }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            val first = launch { model.observeModels("old") }
            runCurrent()
            first.cancel()
            val second = launch { model.observeModels("new") }
            runCurrent()
            assertEquals(2, session.queries.size)
            old.complete(ProviderCatalog(scope = "all"))
            runCurrent()
            assertTrue(model.state.value.loading)
            assertNotEquals("scoped", model.state.value.catalog?.scope)
            next.complete(ProviderCatalog(scope = "scoped"))
            runCurrent()
            assertEquals("scoped", model.state.value.catalog?.scope)
            assertFalse(model.state.value.loading)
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
            assertEquals(fresh, model.state.value.catalog)
            service.state.value = Readiness.Partial(ProviderSetupState(catalog = fresh, error = "Disconnected")); runCurrent()
            assertEquals("Disconnected", model.state.value.loadError)
            assertEquals(fresh, model.state.value.catalog)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun successfulSharedPublicationRecoversProviderDisplayAndReadiness() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val service = ProviderScenario()
            service.state.value = Readiness.Partial(ProviderSetupState(error = "Startup failed"))
            val choice = AvailableModel("test", "model", "Model")
            val catalog = ProviderCatalog(
                providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(choice),
                defaultModel = choice.ref,
            )
            val model = ProvidersViewModel(service.mock)
            store.put("providers", model)
            service.state.value = providerFixtureState(catalog); runCurrent()
            assertIs<Readiness.Ready<ProviderSessionState>>(service.state.value)
            assertEquals(catalog, model.state.value.catalog)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aCancelledProviderQueryCannotReplaceTheCurrentSearch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val old = CompletableDeferred<Result<ProviderCatalog, String>>()
            val next = CompletableDeferred<Result<ProviderCatalog, String>>()
            var requests = 0
            val session = ProviderScenario().apply {
                queryAction = {
                    if (requests++ == 0) withContext(NonCancellable) { old.await() }
                    else next.await()
                }
            }
            val model = fixtureProviderSelection(session.mock)
            store.put("screen", model)
            val first = launch { model.load("") }
            runCurrent()
            first.cancel()
            val second = launch { model.load("current") }
            runCurrent()
            old.complete(Result.Failure("Old request failed"))
            runCurrent()
            assertNull(model.state.value.error)
            assertTrue(model.state.value.loading)
            val current = ProviderCatalog(providers = listOf(provider), providerMatches = listOf("test"))
            next.complete(Result.Success(current))
            runCurrent()
            assertEquals(listOf(provider), model.state.value.providers)
            assertNull(model.state.value.error)
            assertFalse(model.state.value.loading)
            second.cancel()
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
                defaultModel = first.ref,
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
            assertEquals("Save failed", model.select(second.ref).assertFailure())
            model.select(second.ref).assertSuccess()
            assertEquals(2, attempts)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
}
