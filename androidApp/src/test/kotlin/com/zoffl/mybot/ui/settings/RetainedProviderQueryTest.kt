package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.result.Result

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.settings.ProviderSessions
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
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
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.ModelProvider

@OptIn(ExperimentalCoroutinesApi::class)
class RetainedProviderQueryTest {
    @Test
    fun twoScreenInstancesKeepTheirOwnSearchAndDoNotCancelEachOther() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val clients = mutableListOf<FakeProviderSession>()
            val sessions = ProviderSessions { FakeProviderSession().also(clients::add) }
            val first = DefaultModelViewModel(sessions, AppStateService())
            val second = DefaultModelViewModel(sessions, AppStateService())
            store.put("first", first); store.put("second", second)
            first.editSearch("first"); first.query("all"); runCurrent()
            second.editSearch("second"); second.query("scoped"); runCurrent()
            val secondCancellations = clients[1].cancellations
            first.pause(); runCurrent()
            assertEquals(secondCancellations, clients[1].cancellations)
            assertEquals("second", second.state.value.search)
            first.resume(); runCurrent()
            assertEquals(ProviderQuery(modelSearch = "first", scope = "all"), clients[0].queries.last())
            assertEquals(ProviderQuery(modelSearch = "second", scope = "scoped"), clients[1].queries.last())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun providerPickerRestoresItsOwnSearchAfterBeingPaused() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val session = FakeProviderSession()
            val model = ProviderSelectionViewModel(ProviderSessions { session }, "oauth")
            store.put("picker", model)
            model.editSearch("account"); runCurrent()
            model.pause(); model.resume(); runCurrent()
            assertEquals(ProviderQuery(providerSearch = "account", method = "oauth"), session.queries.last())
            assertEquals("account", model.state.value.search)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun leavingThePickerCancelsItsPendingQueryAndClosesOnlyItsSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var cancelled = false
            val session = FakeProviderSession().apply {
                queryAction = { try { awaitCancellation() } finally { cancelled = true } }
            }
            val model = ProviderSelectionViewModel(ProviderSessions { session }, "oauth")
            store.put("picker", model)
            model.resume(); runCurrent(); model.pause(); runCurrent()
            assertTrue(cancelled)
            assertNull(model.state.value.catalog)
            store.clear()
            assertTrue(session.closed)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
    @Test
    fun aLateCancelledQueryCannotReplaceTheNewQueryOrClearItsLoadingState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val old = CompletableDeferred<ProviderCatalog>()
            val next = CompletableDeferred<ProviderCatalog>()
            val session = FakeProviderSession().apply {
                queryAction = { query ->
                    if (query.modelSearch == "old") withContext(NonCancellable) { Result.Success(old.await()) }
                    else Result.Success(next.await())
                }
            }
            val model = DefaultModelViewModel(ProviderSessions { session }, AppStateService())
            store.put("models", model)
            model.editSearch("old"); runCurrent()
            model.editSearch("new"); runCurrent()
            old.complete(ProviderCatalog(scope = "all")); runCurrent()
            assertTrue(model.state.value.loading)
            assertNull(model.state.value.catalog)
            next.complete(ProviderCatalog(scope = "scoped")); runCurrent()
            assertEquals("scoped", model.state.value.catalog?.scope)
            assertFalse(model.state.value.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun providerListAcceptsItsOwnRevalidationAndFailureWithoutDiscardingCachedData() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val cached = ProviderCatalog(scope = "all")
            val fresh = ProviderCatalog(scope = "scoped")
            val session = FakeProviderSession().apply { loadAction = { Result.Success(cached) } }
            val model = ProvidersViewModel(ProviderSessions { session }, AppStateService())
            store.put("providers", model)
            model.resume(); runCurrent()
            assertEquals(cached, model.state.value.catalog)
            session.catalog.value = fresh; runCurrent()
            assertEquals(fresh, model.state.value.catalog)
            session.failure.value = "Disconnected"; runCurrent()
            assertEquals("Disconnected", model.state.value.error)
            assertEquals(fresh, model.state.value.catalog)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun searchEditsDuringAModelSaveRunAfterTheWriteWithoutCancellingIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val saved = CompletableDeferred<ProviderCatalog>()
            val session = FakeProviderSession().apply { saveAction = { Result.Success(saved.await()) } }
            val model = DefaultModelViewModel(ProviderSessions { session }, AppStateService())
            store.put("models", model)
            model.resume(); runCurrent()
            model.select(ModelRef("provider", "model")); runCurrent()
            val cancellations = session.cancellations
            val requests = session.queries.size
            model.editSearch("latest")
            model.query("all")
            runCurrent()
            assertTrue(model.state.value.saving)
            assertEquals(cancellations, session.cancellations)
            assertEquals(requests, session.queries.size)
            saved.complete(ProviderCatalog()); runCurrent()
            assertFalse(model.state.value.saving)
            assertEquals(ProviderQuery(modelSearch = "latest", scope = "all"), session.queries.last())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aSuccessfulProvidersReadRecoversFailedStartupReadiness() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val service = AppStateService()
            service.initializeProviders(Result.Failure("Startup failed"))
            val modelChoice = AvailableModel("test", "model", "Model")
            val catalog = ProviderCatalog(
                providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(modelChoice), defaultModel = modelChoice.ref)
            val session = FakeProviderSession().apply { loadAction = { Result.Success(catalog) } }
            val model = ProvidersViewModel(ProviderSessions { session }, service)
            store.put("providers", model)
            model.resume(); runCurrent()
            assertTrue(service.state.value.readiness.model)
            assertNull(service.state.value.providerFailure)
            assertEquals(catalog, model.state.value.catalog)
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
            val session = FakeProviderSession().apply {
                queryAction = {
                    if (requests++ == 0) withContext(NonCancellable) { old.await() }
                    else next.await()
                }
            }
            val model = DefaultModelViewModel(ProviderSessions { session }, AppStateService())
            store.put("screen", model)
            model.editSearch("old"); runCurrent()
            model.editSearch("new"); runCurrent()
            old.complete(Result.Failure("Old request failed")); runCurrent()
            assertNull(model.state.value.error)
            assertTrue(model.state.value.loading)
            assertNull(model.state.value.catalog)
            val current = ProviderCatalog(scope = "all")
            next.complete(Result.Success(current)); runCurrent()
            assertEquals(current, model.state.value.catalog)
            assertNull(model.state.value.error)
            assertFalse(model.state.value.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aLateCancelledProviderFailureCannotReplaceTheCurrentRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val old = CompletableDeferred<Result<ProviderCatalog, String>>()
            val next = CompletableDeferred<Result<ProviderCatalog, String>>()
            var requests = 0
            val session = FakeProviderSession().apply {
                loadAction = {
                    if (requests++ == 0) withContext(NonCancellable) { old.await() }
                    else next.await()
                }
            }
            val model = ProvidersViewModel(ProviderSessions { session }, AppStateService())
            store.put("screen", model)
            model.resume(); runCurrent()
            model.resume(); runCurrent()
            old.complete(Result.Failure("Old request failed")); runCurrent()
            assertNull(model.state.value.error)
            assertTrue(model.state.value.loading)
            assertNull(model.state.value.catalog)
            val current = ProviderCatalog(scope = "all")
            next.complete(Result.Success(current)); runCurrent()
            assertEquals(current, model.state.value.catalog)
            assertNull(model.state.value.error)
            assertFalse(model.state.value.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun aLateCancelledPickerFailureCannotReplaceTheCurrentQuery() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val old = CompletableDeferred<Result<ProviderCatalog, String>>()
            val next = CompletableDeferred<Result<ProviderCatalog, String>>()
            var requests = 0
            val session = FakeProviderSession().apply {
                queryAction = {
                    if (requests++ == 0) withContext(NonCancellable) { old.await() }
                    else next.await()
                }
            }
            val model = ProviderSelectionViewModel(ProviderSessions { session }, "oauth")
            store.put("screen", model)
            model.editSearch("old"); runCurrent()
            model.editSearch("new"); runCurrent()
            old.complete(Result.Failure("Old request failed")); runCurrent()
            assertNull(model.state.value.error)
            assertTrue(model.state.value.loading)
            assertNull(model.state.value.catalog)
            val current = ProviderCatalog(scope = "all")
            next.complete(Result.Success(current)); runCurrent()
            assertEquals(current, model.state.value.catalog)
            assertNull(model.state.value.error)
            assertFalse(model.state.value.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

}
