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
            val sessions = ProviderSessions(AppStateService()) { FakeProviderSession().also(clients::add) }
            val first = DefaultModelViewModel(sessions)
            val second = DefaultModelViewModel(sessions)
            store.put("first", first); store.put("second", second)
            first.editSearch("first"); first.query("all"); runCurrent()
            second.editSearch("second"); second.query("scoped"); runCurrent()
            val secondCancellations = clients.single().cancellations
            first.pause(); runCurrent()
            assertEquals(secondCancellations, clients.single().cancellations)
            assertEquals("second", second.state.value.search)
            first.resume(); runCurrent()
            assertTrue(ProviderQuery(modelSearch = "first", scope = "all") in clients.single().queries)
            assertTrue(ProviderQuery(modelSearch = "second", scope = "scoped") in clients.single().queries)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun providerPickerRestoresItsOwnSearchAfterBeingPaused() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val session = FakeProviderSession()
            val model = ProviderSelectionViewModel(ProviderSessions(AppStateService()) { session }, "oauth")
            store.put("picker", model)
            model.editSearch("account"); runCurrent()
            model.pause(); model.resume(); runCurrent()
            assertEquals(ProviderQuery(providerSearch = "account", method = "oauth"), session.queries.last())
            assertEquals("account", model.state.value.search)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun leavingThePickerCancelsItsPendingQueryAndKeepsTheBackend() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            var cancelled = false
            val session = FakeProviderSession().apply {
                queryAction = { try { awaitCancellation() } finally { cancelled = true } }
            }
            val model = ProviderSelectionViewModel(ProviderSessions(AppStateService()) { session }, "oauth")
            store.put("picker", model)
            model.resume(); runCurrent(); model.pause(); runCurrent()
            assertTrue(cancelled)
            assertNotEquals("scoped", model.state.value.catalog?.scope)
            store.clear()
            assertFalse(session.closed)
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
            val model = DefaultModelViewModel(ProviderSessions(AppStateService()) { session })
            store.put("models", model)
            model.editSearch("old"); runCurrent()
            model.editSearch("new"); runCurrent()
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
            val service = AppStateService()
            val model = ProvidersViewModel(service)
            store.put("providers", model)
            val fresh = ProviderCatalog(scope = "scoped")
            service.publishCatalog(fresh); runCurrent()
            assertEquals(fresh, model.state.value.catalog)
            service.update { it.copy(providerFailure = "Disconnected") }; runCurrent()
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
            val model = DefaultModelViewModel(ProviderSessions(AppStateService()) { session })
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
    fun successfulSharedPublicationRecoversProviderDisplayAndReadiness() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val service = AppStateService()
            service.initializeProviders(Result.Failure("Startup failed"))
            val choice = AvailableModel("test", "model", "Model")
            val catalog = ProviderCatalog(providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(choice), defaultModel = choice.ref)
            val model = ProvidersViewModel(service)
            store.put("providers", model)
            service.publishCatalog(catalog); runCurrent()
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
            val model = DefaultModelViewModel(ProviderSessions(AppStateService()) { session })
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
            val model = ProviderSelectionViewModel(ProviderSessions(AppStateService()) { session }, "oauth")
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

}
