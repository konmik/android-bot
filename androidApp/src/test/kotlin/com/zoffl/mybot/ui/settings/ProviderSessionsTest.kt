package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.settings.ProviderSessions
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.AuthPrompt
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderSessionsTest {
    private fun test(action: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try { action() } finally { Dispatchers.resetMain() }
    }

    @Test
    fun repeatedConsumersKeepOneClientAndLoadTheCatalogueOnce() = test {
        var creations = 0
        var loads = 0
        val sessions = ProviderSessions(AppStateService()) {
            creations++
            FakeProviderSession().apply { loadAction = { loads++; Result.Success(ProviderCatalog()) } }
        }
        try {
            repeat(3) {
                val handle = sessions.open().assertSuccess()
                handle.load().assertSuccess()
                handle.close()
            }
            assertEquals(1, creations)
            assertEquals(1, loads)
        } finally { sessions.close() }
    }

    @Test
    fun concurrentConsumersShareTheLoadAndCancellingOneDoesNotStopIt() = test {
        val pending = CompletableDeferred<ProviderCatalog>()
        var loads = 0
        val backend = FakeProviderSession().apply { loadAction = { loads++; Result.Success(pending.await()) } }
        val sessions = ProviderSessions(AppStateService()) { backend }
        try {
            val first = sessions.open().assertSuccess()
            val second = sessions.open().assertSuccess()
            val abandoned = async { first.load() }
            val waiting = async { second.load() }
            runCurrent()
            first.close(); runCurrent()
            assertTrue(abandoned.isCancelled)
            val catalog = ProviderCatalog(scope = "scoped")
            pending.complete(catalog)
            assertEquals(catalog, waiting.await().assertSuccess())
            assertEquals(1, loads)
            assertFalse(backend.closed)
        } finally { sessions.close() }
    }

    @Test
    fun failedBackgroundLoadCanRetryAfterItsOnlyConsumerWasCancelled() = test {
        val failed = CompletableDeferred<Unit>()
        var loads = 0
        val backend = FakeProviderSession().apply { loadAction = {
            if (++loads == 1) { failed.await(); Result.Failure("Unavailable") } else Result.Success(ProviderCatalog())
        } }
        val sessions = ProviderSessions(AppStateService()) { backend }
        try {
            val first = sessions.open().assertSuccess()
            val waiting = async { first.load() }
            runCurrent(); first.close(); failed.complete(Unit); runCurrent()
            assertTrue(waiting.isCancelled)
            sessions.load().assertSuccess()
            assertEquals(2, loads)
        } finally { sessions.close() }
    }

    @Test
    fun closingOneHandleKeepsTheBackendWorkingAndVisibleUntilTheOwnerCloses() = test {
        val backend = FakeProviderSession()
        val sessions = ProviderSessions(AppStateService()) { backend }
        try {
            val first = sessions.open().assertSuccess()
            first.load().assertSuccess()
            backend.working.value = true; runCurrent()
            first.close(); runCurrent()
            assertFalse(backend.closed)
            assertTrue(sessions.working.value)
            sessions.setUiVisible(true)
            assertTrue(backend.visible)
            backend.working.value = false; runCurrent()
            assertFalse(sessions.working.value)
        } finally { sessions.close() }
        assertTrue(backend.closed)
    }

    @Test
    fun queryResultsStayWithTheirHandleAndDoNotReplaceTheSharedCatalogue() = test {
        val choice = AvailableModel("test", "base", "Base")
        val canonical = ProviderCatalog(models = listOf(choice), defaultModel = choice.ref)
        val pending = CompletableDeferred<Unit>()
        val backend = FakeProviderSession().apply {
            loadAction = { Result.Success(canonical) }
            queryAction = { query ->
                if (query.modelSearch == "pending") { pending.complete(Unit); awaitCancellation() }
                Result.Success(canonical.copy(models = emptyList(), scope = query.modelSearch))
            }
        }
        val state = AppStateService()
        val sessions = ProviderSessions(state) { backend }
        try {
            val first = sessions.open().assertSuccess()
            val second = sessions.open().assertSuccess()
            first.query(ProviderQuery(modelSearch = "first")).assertSuccess()
            second.query(ProviderQuery(modelSearch = "second")).assertSuccess()
            assertEquals("first", first.catalog.value?.scope)
            assertEquals("second", second.catalog.value?.scope)
            assertEquals(canonical, state.state.value.providerCatalog)
            val waiting = async { first.query(ProviderQuery(modelSearch = "pending")) }
            pending.await(); first.cancelRequests(); runCurrent()
            assertTrue(waiting.isCancelled)
            assertEquals("second", second.catalog.value?.scope)
            assertEquals(0, backend.cancellations)
        } finally { sessions.close() }
    }

    @Test
    fun aCanonicalEventDuringAQueryPreservesFreshMetadataAndReprojectsItsRows() = test {
        val first = AvailableModel("test", "first", "First")
        val second = AvailableModel("test", "second", "Second")
        val canonical = ProviderCatalog(models = listOf(first), defaultModel = first.ref)
        val fresh = canonical.copy(models = listOf(first, second), defaultModel = second.ref)
        val pending = CompletableDeferred<ProviderCatalog>()
        var requests = 0
        val backend = FakeProviderSession().apply {
            loadAction = { Result.Success(canonical) }
            queryAction = { if (requests++ == 0) Result.Success(pending.await()) else Result.Success(fresh.copy(models = listOf(second))) }
        }
        val state = AppStateService()
        val sessions = ProviderSessions(state) { backend }
        try {
            val handle = sessions.open().assertSuccess()
            val query = async { handle.query(ProviderQuery(modelSearch = "second")) }
            runCurrent()
            backend.catalog.value = fresh; runCurrent()
            pending.complete(canonical.copy(models = emptyList()))
            assertEquals(second.ref, query.await().assertSuccess().defaultModel)
            runCurrent()
            assertEquals(2, requests)
            assertEquals(listOf(second), handle.catalog.value?.models)
            assertEquals(fresh, state.state.value.providerCatalog)
        } finally { sessions.close() }
    }

    @Test
    fun canonicalEventsAndMutationsUpdateEverySharedConsumer() = test {
        val state = AppStateService()
        val backend = FakeProviderSession()
        val sessions = ProviderSessions(state) { backend }
        try {
            val handle = sessions.open().assertSuccess()
            handle.load().assertSuccess()
            val updated = ProviderCatalog(defaultModel = ModelRef("test", "updated"))
            backend.catalog.value = updated; runCurrent()
            assertEquals(updated, state.state.value.providerCatalog)
            val saved = updated.copy(defaultModel = ModelRef("test", "saved"))
            backend.saveAction = { Result.Success(saved) }
            handle.setDefault(saved.defaultModel!!).assertSuccess()
            assertEquals(saved, state.state.value.providerCatalog)
            val authenticated = saved.copy(defaultModel = ModelRef("test", "authenticated"))
            backend.loginAction = { _, _ -> Result.Success(authenticated) }
            handle.login("test", "api_key").assertSuccess()
            assertEquals(authenticated, state.state.value.providerCatalog)
            handle.close()
            assertEquals(authenticated, sessions.load().assertSuccess())
        } finally { sessions.close() }
    }

    @Test
    fun lateInitialLoadCannotReplaceANewerCanonicalEvent() = test {
        val waiting = CompletableDeferred<ProviderCatalog>()
        val backend = FakeProviderSession().apply { loadAction = { Result.Success(waiting.await()) } }
        val state = AppStateService()
        val sessions = ProviderSessions(state) { backend }
        try {
            val load = async { sessions.load() }
            runCurrent()
            val fresh = ProviderCatalog(defaultModel = ModelRef("test", "fresh"))
            backend.catalog.value = fresh; runCurrent()
            waiting.complete(ProviderCatalog())
            assertEquals(fresh, load.await().assertSuccess())
            assertEquals(fresh, state.state.value.providerCatalog)
        } finally { sessions.close() }
    }

    @Test
    fun lateMutationsCannotReplaceANewerCanonicalEvent() = test {
        val saved = CompletableDeferred<ProviderCatalog>()
        val authenticated = CompletableDeferred<ProviderCatalog>()
        val backend = FakeProviderSession().apply {
            saveAction = { Result.Success(saved.await()) }
            loginAction = { _, _ -> Result.Success(authenticated.await()) }
        }
        val state = AppStateService()
        val sessions = ProviderSessions(state) { backend }
        try {
            val handle = sessions.open().assertSuccess()
            handle.load().assertSuccess()
            val save = async { handle.setDefault(ModelRef("test", "saved")) }
            runCurrent()
            val fresh = ProviderCatalog(defaultModel = ModelRef("test", "fresh"))
            backend.catalog.value = fresh; runCurrent()
            saved.complete(ProviderCatalog())
            assertEquals(fresh, save.await().assertSuccess())
            val login = async { handle.login("test", "api_key") }
            runCurrent()
            val latest = fresh.copy(defaultModel = ModelRef("test", "latest"))
            backend.catalog.value = latest; runCurrent()
            authenticated.complete(fresh)
            assertEquals(latest, login.await().assertSuccess())
            assertEquals(latest, state.state.value.providerCatalog)
        } finally { sessions.close() }
    }

    @Test
    fun completedRefreshReleasesOwnershipBeforeAnotherHandleRefreshes() = test {
        val backend = FakeProviderSession().apply { refreshAction = { Result.Success(ProviderCatalog(refreshing = true)) } }
        val sessions = ProviderSessions(AppStateService()) { backend }
        try {
            val first = sessions.open().assertSuccess()
            val second = sessions.open().assertSuccess()
            first.load().assertSuccess()
            first.refresh().assertSuccess()
            backend.catalog.value = ProviderCatalog(); runCurrent()
            second.refresh().assertSuccess()
            first.close()
            assertEquals(0, backend.refreshCancellations)
            second.cancelRefresh()
            assertEquals(1, backend.refreshCancellations)
        } finally { sessions.close() }
    }

    @Test
    fun aLateRefreshResponseCannotRestartACompletedRefresh() = test {
        val pending = CompletableDeferred<ProviderCatalog>()
        val backend = FakeProviderSession().apply { refreshAction = { Result.Success(pending.await()) } }
        val state = AppStateService()
        val sessions = ProviderSessions(state) { backend }
        try {
            val handle = sessions.open().assertSuccess()
            handle.load().assertSuccess()
            val refresh = async { handle.refresh() }
            runCurrent()
            backend.catalog.value = ProviderCatalog(refreshing = true); runCurrent()
            backend.catalog.value = ProviderCatalog(); runCurrent()
            pending.complete(ProviderCatalog(refreshing = true))
            assertFalse(refresh.await().assertSuccess().refreshing)
            assertFalse(state.state.value.providerCatalog!!.refreshing)
        } finally { sessions.close() }
    }

    @Test
    fun anAuthObserverStartedDuringLoginNeverReceivesAnotherHandlesPrompts() = test {
        val completed = CompletableDeferred<Unit>()
        val backend = FakeProviderSession().apply {
            loginAction = { provider, _ ->
                auth.value = ProviderAuthState(prompt = AuthPrompt(provider, "secret", "Key"))
                if (provider == "first") completed.await() else awaitCancellation()
                Result.Success(ProviderCatalog())
            }
        }
        val sessions = ProviderSessions(AppStateService()) { backend }
        try {
            val first = sessions.open().assertSuccess()
            val second = sessions.open().assertSuccess()
            val login = async { first.login("first", "api_key") }
            runCurrent()
            val seen = mutableListOf<String?>()
            val observation = launch { first.auth.collect { seen.add(it.prompt?.id) } }
            runCurrent()
            completed.complete(Unit); login.await()
            val otherLogin = async { second.login("second", "api_key") }
            runCurrent()
            assertFalse("second" in seen)
            assertEquals("first", first.auth.value.prompt?.id)
            observation.cancel(); otherLogin.cancel()
        } finally { sessions.close() }
    }

    @Test
    fun loginPublishesItsTerminalAuthenticationStateBeforeReleasingOwnership() = test {
        val backend = FakeProviderSession().apply {
            loginAction = { _, _ ->
                auth.value = ProviderAuthState(running = true, prompt = AuthPrompt("prompt", "secret", "Key"))
                auth.value = ProviderAuthState()
                Result.Success(ProviderCatalog())
            }
        }
        val sessions = ProviderSessions(AppStateService()) { backend }
        try {
            val handle = sessions.open().assertSuccess()
            handle.login("test", "api_key").assertSuccess()
            assertEquals(ProviderAuthState(), handle.auth.value)
        } finally { sessions.close() }
    }

    @Test
    fun aFailedProjectionRefreshCannotTurnASavedDefaultIntoASaveFailure() = test {
        val state = AppStateService()
        val selected = ModelRef("test", "selected")
        val backend = FakeProviderSession().apply { saveAction = { Result.Success(ProviderCatalog(defaultModel = selected)) } }
        val sessions = ProviderSessions(state) { backend }
        try {
            val handle = sessions.open().assertSuccess()
            handle.query(ProviderQuery(modelSearch = "selected")).assertSuccess()
            backend.queryAction = { Result.Failure("Query stopped") }
            assertEquals(selected, handle.setDefault(selected).assertSuccess().defaultModel)
            runCurrent()
            assertEquals(selected, state.state.value.providerCatalog?.defaultModel)
        } finally { sessions.close() }
    }
}
