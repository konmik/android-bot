package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.fixtures.fixtureProviderSelection
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import kotlin.test.assertIs
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider

@OptIn(ExperimentalCoroutinesApi::class)
class RetainedProviderQueryTest {
    @Test
    fun thrownQueriesShowAnErrorAndLaterQueriesCanSucceed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var failure: Exception? = IllegalStateException()
            val catalog = ProviderCatalog(scope = "all")
            val session = ProviderScenario().apply {
                queryAction = { failure?.let { throw it }; Result.Success(catalog) }
            }
            val models = DefaultModelViewModel(session.mock)
            val providers = fixtureProviderSelection(session.mock)
            store.put("models", models)
            store.put("providers", providers)
            runCurrent()
            assertEquals("Could not load model settings.", models.state.value.error)
            assertEquals("Could not load provider settings.", providers.state.value.error)
            assertFalse(models.state.value.loading)
            assertFalse(providers.state.value.loading)
            failure = IllegalStateException("Catalogue unavailable")
            models.editSearch("next")
            providers.editSearch("account")
            runCurrent()
            assertEquals("Catalogue unavailable", models.state.value.error)
            assertEquals("Catalogue unavailable", providers.state.value.error)
            failure = null
            models.editSearch("")
            providers.editSearch("")
            runCurrent()
            assertEquals(catalog, models.state.value.catalog)
            assertEquals(catalog, providers.state.value.catalog)
            assertNull(models.state.value.error)
            assertNull(providers.state.value.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aCanonicalPublicationBeforeQueryCompletionDiscardsItsObsoleteRowsAndReloadsOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val first = AvailableModel("test", "first", "First")
            val second = AvailableModel("test", "second", "Second")
            val initial = ProviderCatalog(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(first, second), defaultModel = first.ref)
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
            model.editSearch("match"); runCurrent()
            assertEquals(listOf(ProviderQuery(modelSearch = "match"), ProviderQuery(modelSearch = "match")), session.queries)
            assertEquals(listOf(currentRows), published.filterNotNull().distinct())
            assertEquals(currentRows, model.state.value.catalog)
            assertEquals("match", model.state.value.search)
            assertFalse(model.state.value.loading)
            assertNull(model.state.value.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun repeatedSearchTextKeepsItsPendingReadAndPublishesItsResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val choice = AvailableModel("test", "selected", "Selected")
            val catalog = ProviderCatalog(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(choice), defaultModel = choice.ref)
            val pending = CompletableDeferred<ProviderCatalog>()
            var cancelled = false
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(catalog)
                queryAction = {
                    try { Result.Success(pending.await()) }
                    finally { if (!pending.isCompleted) cancelled = true }
                }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            model.editSearch("Selected"); runCurrent()
            assertTrue(model.state.value.loading)
            model.editSearch("Selected"); runCurrent()
            assertEquals(listOf(ProviderQuery(modelSearch = "Selected")), session.queries)
            assertFalse(cancelled)
            assertTrue(model.state.value.loading)
            pending.complete(catalog); runCurrent()
            assertEquals(catalog, model.state.value.catalog)
            assertEquals("Selected", model.state.value.search)
            assertFalse(model.state.value.loading)
            assertNull(model.state.value.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun repeatedSelectionsCannotReplaceAnActiveWriteButAnotherSelectionWorksAfterItFinishes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val first = AvailableModel("test", "first", "First")
            val second = AvailableModel("test", "second", "Second")
            val catalog = ProviderCatalog(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(first, second), defaultModel = first.ref)
            val pending = CompletableDeferred<ProviderCatalog>()
            val writes = mutableListOf<ModelRef>()
            val session = ProviderScenario().apply {
                state.value = providerFixtureState(catalog)
                saveAction = { selected ->
                    writes.add(selected)
                    Result.Success(if (selected == first.ref) pending.await() else catalog.copy(defaultModel = selected))
                }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            runCurrent()
            model.select(first.ref)
            model.select(second.ref)
            runCurrent()
            assertTrue(model.state.value.saving)
            model.select(second.ref); runCurrent()
            assertEquals(listOf(first.ref), writes)
            pending.complete(catalog); runCurrent()
            assertFalse(model.state.value.saving)
            assertEquals(first.ref, model.state.value.catalog?.defaultModel)
            model.select(second.ref); runCurrent()
            assertEquals(listOf(first.ref, second.ref), writes)
            assertEquals(second.ref, model.state.value.catalog?.defaultModel)
            assertFalse(model.state.value.saving)
            assertFalse(model.state.value.loading)
            assertNull(model.state.value.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun twoScreenInstancesKeepTheirOwnSearchAndDoNotCancelEachOther() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val pending = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply {
                queryAction = { query -> Result.Success(if (query.modelSearch == "second") pending.await() else ProviderCatalog()) }
            }
            val first = DefaultModelViewModel(session.mock)
            val second = DefaultModelViewModel(session.mock)
            store.put("first", first); store.put("second", second)
            runCurrent()
            second.editSearch("second"); second.query("scoped"); runCurrent()
            first.editSearch("first"); first.query("all"); runCurrent()
            assertTrue(second.state.value.loading)
            pending.complete(ProviderCatalog(scope = "scoped")); runCurrent()
            assertEquals("scoped", second.state.value.catalog?.scope)
            assertFalse(second.state.value.loading)
            assertEquals("second", second.state.value.search)
            assertEquals("first", first.state.value.search)
            assertEquals(listOf(ProviderQuery(), ProviderQuery(), ProviderQuery(modelSearch = "second", scope = "scoped"),
                ProviderQuery(modelSearch = "first", scope = "all")), session.queries)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun providerPickerLoadsOnCreationAndWhenTheSearchOrMethodChanges() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val session = ProviderScenario()
            val model = fixtureProviderSelection(session.mock)
            store.put("picker", model)
            runCurrent()
            val initial = ProviderQuery(method = "oauth")
            assertEquals(listOf(initial), session.queries)
            assertNotNull(model.state.value.catalog)
            model.editSearch("account"); runCurrent()
            val loaded = model.state.value.catalog
            session.state.value = providerFixtureState(ProviderCatalog(scope = "all"))
            model.editSearch("account")
            runCurrent()
            assertEquals(listOf(initial, initial.copy(providerSearch = "account")), session.queries)
            assertFalse(model.state.value.loading)
            assertEquals(loaded, model.state.value.catalog)
            assertEquals("account", model.state.value.search)

            model.selectMethod(ProviderSelectionMethod.Account)
            runCurrent()
            assertEquals(2, session.queries.size)
            model.selectMethod(ProviderSelectionMethod.ApiKey)
            assertNull(model.state.value.catalog)
            assertTrue(model.state.value.loading)
            runCurrent()
            assertEquals(initial.copy(providerSearch = "account", method = "api_key"), session.queries.last())
            assertEquals(3, session.queries.size)
            assertFalse(model.state.value.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun clearingThePickerCancelsItsPendingQueryAndKeepsTheBackend() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var cancelled = false
            val session = ProviderScenario().apply {
                queryAction = { try { awaitCancellation() } finally { cancelled = true } }
            }
            val model = fixtureProviderSelection(session.mock)
            store.put("picker", model)
            runCurrent()
            assertFalse(cancelled)
            assertNotEquals("scoped", model.state.value.catalog?.scope)
            store.clear(); runCurrent()
            assertTrue(cancelled)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
    @Test
    fun aRetainedPickerFinishesLoadingAfterItsScreenStopsCollecting() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val pending = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply { queryAction = { Result.Success(pending.await()) } }
            val model = fixtureProviderSelection(session.mock)
            store.put("picker", model)
            val observing = backgroundScope.launch { model.state.collect { } }
            runCurrent()
            assertTrue(model.state.value.loading)
            observing.cancel(); runCurrent()
            assertTrue(model.state.value.loading)
            pending.complete(ProviderCatalog(scope = "all")); runCurrent()
            assertEquals("all", model.state.value.catalog?.scope)
            assertFalse(model.state.value.loading)
            assertEquals(1, session.queries.size)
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
            runCurrent()
            assertEquals(1, session.queries.size)
            session.state.value = providerFixtureState(ProviderCatalog(scope = "scoped")); runCurrent()
            assertEquals(2, session.queries.size)
            assertFalse(old.isCompleted)
            next.complete(ProviderCatalog(scope = "scoped")); runCurrent()
            assertEquals("scoped", model.state.value.catalog?.scope)
            assertFalse(model.state.value.loading)
            old.complete(Result.Failure("obsolete")); runCurrent()
            assertEquals("scoped", model.state.value.catalog?.scope)
            assertNull(model.state.value.error)
            assertFalse(model.state.value.loading)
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
                queryAction = { query ->
                    if (query.modelSearch == "old") withContext(NonCancellable) { Result.Success(old.await()) }
                    else Result.Success(next.await())
                }
            }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            model.editSearch("old"); runCurrent()
            model.editSearch("new"); runCurrent()
            assertEquals(2, session.queries.size)
            old.complete(ProviderCatalog(scope = "all")); runCurrent()
            assertTrue(model.state.value.loading)
            assertNotEquals("scoped", model.state.value.catalog?.scope)
            next.complete(ProviderCatalog(scope = "scoped")); runCurrent()
            assertEquals("scoped", model.state.value.catalog?.scope)
            assertFalse(model.state.value.loading)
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
            assertEquals(fresh, assertIs<Readiness.Partial<ProviderSetupState>>(model.state.value).state.catalog)
            service.state.value = Readiness.Partial(ProviderSetupState(catalog = fresh, error = "Disconnected")); runCurrent()
            assertEquals("Disconnected", assertIs<Readiness.Partial<ProviderSetupState>>(model.state.value).state.error)
            assertEquals(fresh, assertIs<Readiness.Partial<ProviderSetupState>>(model.state.value).state.catalog)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun searchEditsDuringAModelSaveRunAfterTheWriteWithoutCancellingIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val saved = CompletableDeferred<ProviderCatalog>()
            val session = ProviderScenario().apply { saveAction = { Result.Success(saved.await()) } }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            runCurrent()
            model.select(ModelRef("provider", "model")); runCurrent()
            val requests = session.queries.size
            model.editSearch("latest")
            model.query("all")
            runCurrent()
            assertTrue(model.state.value.saving)
            assertEquals(requests, session.queries.size)
            saved.complete(ProviderCatalog()); runCurrent()
            assertFalse(model.state.value.saving)
            assertEquals(ProviderQuery(modelSearch = "latest", scope = "all"), session.queries.last())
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
            val catalog = ProviderCatalog(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(choice), defaultModel = choice.ref)
            val model = ProvidersViewModel(service.mock)
            store.put("providers", model)
            service.state.value = providerFixtureState(catalog); runCurrent()
            assertIs<Readiness.Ready<ProviderSessionState>>(service.state.value)
            assertEquals(catalog, assertIs<Readiness.Ready<ProviderSessionState>>(model.state.value).state.catalog)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aLateCancelledModelFailureCannotReplaceTheCurrentQuery() = runTest {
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
            val model = DefaultModelViewModel(session.mock)
            store.put("screen", model)
            model.editSearch("old"); runCurrent()
            model.editSearch("new"); runCurrent()
            old.complete(Result.Failure("Old request failed")); runCurrent()
            assertNull(model.state.value.error)
            assertTrue(model.state.value.loading)
            assertNotEquals("scoped", model.state.value.catalog?.scope)
            val current = ProviderCatalog(scope = "all")
            next.complete(Result.Success(current)); runCurrent()
            assertEquals(current, model.state.value.catalog)
            assertNull(model.state.value.error)
            assertFalse(model.state.value.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aCancelledAccountFailureCannotReplaceTheApiKeyQuery() = runTest {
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
            runCurrent()
            model.selectMethod(ProviderSelectionMethod.ApiKey); runCurrent()
            old.complete(Result.Failure("Old request failed")); runCurrent()
            assertNull(model.state.value.error)
            assertTrue(model.state.value.loading)
            assertNotEquals("scoped", model.state.value.catalog?.scope)
            val current = ProviderCatalog(scope = "all")
            next.complete(Result.Success(current)); runCurrent()
            assertEquals(current, model.state.value.catalog)
            assertNull(model.state.value.error)
            assertFalse(model.state.value.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aFailedDefaultSaveKeepsItsErrorAfterTheModelsAreReprojected() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val session = ProviderScenario().apply { saveAction = { Result.Failure("Save failed") } }
            val model = DefaultModelViewModel(session.mock)
            store.put("models", model)
            runCurrent()
            model.select(ModelRef("test", "choice")); runCurrent()
            assertEquals("Save failed", model.state.value.error)
            assertFalse(model.state.value.saving)
            assertFalse(model.state.value.loading)
            model.editSearch("next"); runCurrent()
            assertNull(model.state.value.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun changingModelSearchLeavesTheFailedProviderQueryAlone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var fail = true
            val session = ProviderScenario().apply {
                queryAction = { if (fail) Result.Failure("Query failed") else Result.Success(ProviderCatalog(scope = "all")) }
            }
            val models = DefaultModelViewModel(session.mock)
            val providers = fixtureProviderSelection(session.mock)
            store.put("models", models); store.put("providers", providers)
            runCurrent()
            assertEquals("Query failed", models.state.value.error)
            assertEquals("Query failed", providers.state.value.error)
            fail = false
            providers.editSearch("")
            models.editSearch("next"); runCurrent()
            assertEquals(3, session.queries.size)
            assertEquals("all", models.state.value.catalog?.scope)
            assertNull(models.state.value.error)
            assertNull(providers.state.value.catalog)
            assertEquals("Query failed", providers.state.value.error)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

}
