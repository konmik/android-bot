package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.device.AdbSettingsStore
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.LoadedSearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.settings.CoordinatorInternals
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderCoordinatorCatalog
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.applyRefreshFailure
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelScope
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelUiState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthCopyFeedback
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthStage
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providers.ProvidersUiState
import com.zoffl.mybot.ui.settings.providers.ProvidersViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionUiState
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.searchengine.DefaultEngineState
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderSettingsViewModelsBranchCoverageTest {
    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            action(store)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun providerAuthCoversRestoredPhasesCancelDiscardAndCopyBranches() = test { store ->
        val browser = mockk<AndroidBrowserLauncher> {
            coEvery { openBrowser(any()) } returns Result.Failure("No browser")
        }
        val clipboard = mockk<AndroidClipboard> {
            coEvery { copy("code-1") } returns Result.Failure("")
            coEvery { copy("https://a.test") } returns Result.Success(Unit)
        }
        val scenario = ProviderScenario()
        val cancelledModel = ProviderAuthViewModel(
            scenario.mock,
            scenario.authentication,
            browser,
            clipboard,
            SavedStateHandle(mapOf("provider" to "p", "method" to "oauth", "cancelled" to true)),
        ).also { store.put("cancelled", it) }
        val finishedModel = ProviderAuthViewModel(
            scenario.mock,
            scenario.authentication,
            browser,
            clipboard,
            SavedStateHandle(mapOf("provider" to "p", "method" to "oauth", "finished" to true)),
        ).also { store.put("finished", it) }
        val interruptedModel = ProviderAuthViewModel(
            scenario.mock,
            scenario.authentication,
            browser,
            clipboard,
            SavedStateHandle(mapOf("provider" to "p", "method" to "oauth", "started" to true)),
        ).also { store.put("interrupted", it) }
        runCurrent()
        assertEquals(ProviderAuthStage.Cancelled, cancelledModel.state.value.stage)
        assertEquals(ProviderAuthStage.Finished, finishedModel.state.value.stage)
        assertEquals(UiText.Resource(R.string.provider_auth_interrupted), assertIs<ProviderAuthStage.Failed>(interruptedModel.state.value.stage).error)
        assertIs<Result.Failure<String>>(cancelledModel.respond("x"))
        assertIs<Result.Failure<String>>(cancelledModel.choose("x"))
        cancelledModel.cancel()
        finishedModel.cancel()
        interruptedModel.cancel()
        runCurrent()
        assertEquals(ProviderAuthStage.Cancelled, interruptedModel.state.value.stage)

        val liveScenario = ProviderScenario().apply {
            coEvery { mock.discardProvider("d1") } returns Result.Failure("")
        }
        val live = ProviderAuthViewModel(
            liveScenario.mock,
            liveScenario.authentication,
            browser,
            clipboard,
            SavedStateHandle(mapOf("provider" to "p", "method" to "oauth", "draft-id" to "d1")),
        ).also { store.put("live", it) }
        runCurrent()
        val token = liveScenario.activeSessionToken!!
        liveScenario.auth.value = ProviderAuthState.Active(
            sessionToken = token,
            url = "https://a.test",
            linkMode = ProviderAuthLinkMode.DeviceCode,
            userCode = "code-1",
        )
        runCurrent()
        live.openBrowserAndCopyCode("https://a.test", "code-1")
        runCurrent()
        val activeAfterCode = assertIs<ProviderAuthStage.Active>(live.state.value.stage)
        assertIs<ProviderAuthCopyFeedback.Failed>(activeAfterCode.urlAction?.copyFeedback)
        assertEquals(UiText.Literal("No browser"), activeAfterCode.urlAction?.browserError)

        live.copyUrl("https://a.test")
        runCurrent()
        val activeAfterUrl = assertIs<ProviderAuthStage.Active>(live.state.value.stage)
        assertIs<ProviderAuthCopyFeedback.Copied>(activeAfterUrl.urlAction?.copyFeedback)

        liveScenario.auth.value = ProviderAuthState.Active(
            sessionToken = token,
            url = "https://other.test",
            linkMode = ProviderAuthLinkMode.DeviceCode,
            userCode = "code-2",
        )
        runCurrent()
        assertNull(assertIs<ProviderAuthStage.Active>(live.state.value.stage).urlAction?.copyFeedback)
        assertNull(assertIs<ProviderAuthStage.Active>(live.state.value.stage).urlAction?.browserError)

        live.cancel()
        runCurrent()
        assertEquals(UiText.Resource(R.string.provider_auth_failed), assertIs<ProviderAuthStage.Failed>(live.state.value.stage).error)

        coEvery { liveScenario.mock.discardProvider("d1") } returns Result.Success(Unit)
        live.cancel()
        runCurrent()
        assertEquals(ProviderAuthStage.Cancelled, live.state.value.stage)
    }

    @Test
    fun defaultModelCoversFailureScopesSelectionAndStaleQueryBranches() = test { store ->
        val modelA = AvailableModel("p", "a", "Model A")
        val modelB = AvailableModel("p", "b", "Model B")
        val scopedCatalog = ProviderCatalog(
            models = listOf(modelA, modelB),
            defaultModel = modelRefOf(modelA),
            scope = "scoped",
            hasScopes = true,
            selectionError = "Needs pick",
        )
        val unscopedCatalog = scopedCatalog.copy(hasScopes = false, selectionError = null)
        val queryGate = CompletableDeferred<Result<ProviderCatalog, String>>()
        var failInitial = true
        val scenario = ProviderScenario().apply {
            state.value = Readiness.NotSetUp
            refreshAction = { Result.Failure("skip") }
            queryAction = { query ->
                if (failInitial) Result.Failure("Query failed")
                else if (query.modelSearch == "hang") queryGate.await()
                else Result.Success(if (query.scope == "all") unscopedCatalog else scopedCatalog)
            }
        }
        val vm = DefaultModelViewModel(scenario.mock).also { store.put("dm", it) }
        runCurrent()
        assertEquals(UiText.Literal("Query failed"), assertIs<DefaultModelUiState.Failed>(vm.state.value).error)

        failInitial = false
        scenario.state.value = Readiness.Partial(ProviderSetupState.Failed(UiText.Literal("Setup broken")))
        vm.setSearch("a")
        runCurrent()
        val loaded = assertIs<DefaultModelUiState.Loaded>(vm.state.value)
        assertEquals(DefaultModelScope.Scoped, loaded.scope)
        assertEquals(UiText.Literal("Needs pick"), loaded.error)

        vm.setSearch("a")
        vm.setScope(DefaultModelScope.Scoped)
        vm.setScope(DefaultModelScope.All)
        runCurrent()
        assertNull(assertIs<DefaultModelUiState.Loaded>(vm.state.value).scope)
        vm.setScope(DefaultModelScope.Scoped)

        scenario.saveAction = { Result.Failure("") }
        assertIs<Result.Failure<UiText>>(vm.select(modelRefOf(modelB)))
        runCurrent()
        assertEquals(UiText.Resource(R.string.default_model_error_load), assertIs<DefaultModelUiState.Loaded>(vm.state.value).error)

        scenario.saveAction = { Result.Failure("Denied") }
        assertIs<Result.Failure<UiText>>(vm.select(modelRefOf(modelB)))
        runCurrent()
        assertEquals(UiText.Literal("Denied"), assertIs<DefaultModelUiState.Loaded>(vm.state.value).error)

        scenario.saveAction = { Result.Success(unscopedCatalog) }
        assertIs<Result.Success<Unit>>(vm.select(modelRefOf(modelB)))
        runCurrent()
        assertNull(assertIs<DefaultModelUiState.Loaded>(vm.state.value).error)

        vm.setSearch("hang")
        runCurrent()
        assertTrue(assertIs<DefaultModelUiState.Loaded>(vm.state.value).reloading)
        vm.setSearch("next")
        runCurrent()
        assertFalse(assertIs<DefaultModelUiState.Loaded>(vm.state.value).reloading)
    }

    @Test
    fun providerSelectionCoversRetryErrorLoadedFailureAndCancellation() = test { store ->
        val catalog = ProviderCatalog(
            providers = listOf(
                ModelProvider("a", "Alpha", true, listOf(ProviderMethod("api_key", "API key", "", true, true)), "Connected"),
                ModelProvider("b", "Beta", false, listOf(ProviderMethod("api_key", "API key", "", true, false)), "   "),
            ),
        )
        val hang = CompletableDeferred<Result<ProviderCatalog, String>>()
        var mode = "fail"
        val scenario = ProviderScenario().apply {
            queryAction = { query ->
                when (mode) {
                    "fail" -> Result.Failure("Offline")
                    "ok" -> Result.Success(catalog)
                    "hang" -> hang.await()
                    else -> Result.Failure("Search failed ${query.providerSearch}")
                }
            }
        }
        val vm = ProviderSelectionViewModel(scenario.mock).also { store.put("sel", it) }
        runCurrent()
        assertEquals(UiText.Literal("Offline"), assertIs<ProviderSelectionUiState.Failed>(vm.state.value).error)

        mode = "ok"
        vm.setSearch("")
        runCurrent()
        val loaded = assertIs<ProviderSelectionUiState.Loaded>(vm.state.value)
        assertEquals(2, loaded.providers.size)
        assertNull(loaded.providers[1].status)
        vm.setSearch("")

        mode = "loadedFail"
        vm.setSearch("z")
        runCurrent()
        val loadedError = assertIs<ProviderSelectionUiState.Loaded>(vm.state.value)
        assertEquals(UiText.Literal("Search failed z"), loadedError.error)

        mode = "hang"
        vm.setSearch("z")
        runCurrent()
        assertTrue(assertIs<ProviderSelectionUiState.Loaded>(vm.state.value).searching)
        mode = "ok"
        vm.setSearch("a")
        runCurrent()
        assertFalse(assertIs<ProviderSelectionUiState.Loaded>(vm.state.value).searching)
    }

    @Test
    fun providersViewModelCoversEffortGuardsAndFailureReset() = test { store ->
        val modelA = AvailableModel("p", "a", "Model A")
        val modelB = AvailableModel("p", "b", "Model B")
        val refA = modelRefOf(modelA)
        val refB = modelRefOf(modelB)
        val effort = ModelEffort(refA, listOf("low", "high"), "low")
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("p", "P", true, emptyList(), "Connected")),
            models = listOf(modelA, modelB),
            defaultModel = refA,
            modelEffort = effort,
        )
        val gate = CompletableDeferred<Result<Unit, String>>()
        val scenario = ProviderScenario().apply {
            state.value = providerFixtureState(catalog)
            coEvery { mock.setModelEffort(refA, "high") } coAnswers { gate.await() }
        }
        val vm = ProvidersViewModel(scenario.mock).also { store.put("prov", it) }
        runCurrent()
        assertIs<Result.Success<Unit>>(vm.selectEffort(refA, "low"))
        assertIs<Result.Success<Unit>>(vm.selectEffort(refA, "extreme"))
        assertIs<Result.Success<Unit>>(vm.selectEffort(refB, "high"))

        val first = launch { vm.selectEffort(refA, "high") }
        runCurrent()
        assertIs<Result.Failure<String>>(vm.selectEffort(refA, "high"))
        gate.complete(Result.Failure("Server error"))
        first.join()
        runCurrent()
        assertEquals("Server error", assertIs<ProvidersUiState.Loaded>(vm.state.value).defaultModel.effort?.error)

        val secondGate = CompletableDeferred<Result<Unit, String>>()
        coEvery { scenario.mock.setModelEffort(refA, "high") } coAnswers { secondGate.await() }
        val second = launch { vm.selectEffort(refA, "high") }
        runCurrent()
        scenario.state.value = providerFixtureState(catalog.copy(defaultModel = refB, modelEffort = null))
        secondGate.complete(Result.Failure("Stale"))
        second.join()
        runCurrent()
        assertNull(assertIs<ProvidersUiState.Loaded>(vm.state.value).defaultModel.effort)
    }

    @Test
    fun coordinatorRefreshFailureVirtualScreenAndSearchEngineBranches() = test { store ->
        val loaded = CoordinatorInternals(content = ProviderCoordinatorCatalog.Loaded(ProviderCatalog(refreshing = true)))
        val loadedBlank = applyRefreshFailure(loaded, "   ")
        assertNull((loadedBlank.content as ProviderCoordinatorCatalog.Loaded).catalog.refreshError)
        val loadedMsg = applyRefreshFailure(loaded, "Failed")
        assertEquals("Failed", (loadedMsg.content as ProviderCoordinatorCatalog.Loaded).catalog.refreshError)
        val unloadedMsg = applyRefreshFailure(CoordinatorInternals(), "Offline")
        assertEquals("Offline", (unloadedMsg.content as ProviderCoordinatorCatalog.Unloaded).error)

        val dispatcher = StandardTestDispatcher(testScheduler)
        val writeGate = CompletableDeferred<Result<Unit, String>>()
        val storeMock = mockk<AdbSettingsStore> {
            coEvery { isVirtualScreenAlwaysOn() } returns Result.Success(false)
            coEvery { setVirtualScreenAlwaysOn(true) } coAnswers { writeGate.await() }
        }
        val transport = mockk<AdbTransport> {
            coEvery { setVirtualScreenAlwaysOn(any()) } returns Result.Success(Unit)
        }
        val connection = mockk<AdbConnection> {
            every { state } returns MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected(0L))
        }
        val vss = VirtualScreenSettings(storeMock, transport, connection, mockDispatchers(dispatcher))
        assertIs<Result.Failure<String>>(vss.setAlwaysOn(true))
        vss.ensureLoaded()
        val pendingSave = launch { vss.setAlwaysOn(true) }
        runCurrent()
        assertIs<Result.Failure<String>>(vss.setAlwaysOn(true))
        writeGate.complete(Result.Failure("Write failed"))
        pendingSave.join()

        val searchState = MutableStateFlow<SearchState>(Readiness.Loading)
        val searchStore = mockk<StoredWebSearch> {
            every { state } returns searchState
            coEvery { loadEngine("brave") } throws IllegalArgumentException("Bad engine")
            coEvery { loadEngine("other") } throws IllegalStateException("Boom")
        }
        val badVm = SearchEngineViewModel(searchStore, SavedStateHandle(mapOf("engine-id" to "brave", "adding" to false)))
            .also { store.put("se-bad", it) }
        val otherVm = SearchEngineViewModel(searchStore, SavedStateHandle(mapOf("engine-id" to "other", "adding" to false)))
            .also { store.put("se-other", it) }
        runCurrent()
        assertEquals(UiText.Literal("Bad engine"), assertIs<SearchEngineUiState.Failed>(badVm.state.value).error)
        assertEquals(UiText.Resource(R.string.search_engine_error_load), assertIs<SearchEngineUiState.Failed>(otherVm.state.value).error)

        val engine = SearchEngine("brave", "Brave", hasApiKey = true, requiresKey = true)
        coEvery { searchStore.loadEngine("brave") } returns Result.Success(
            LoadedSearchEngine(engine, "key"),
        )
        val okVm = SearchEngineViewModel(searchStore, SavedStateHandle(mapOf("engine-id" to "brave", "adding" to false)))
            .also { store.put("se-ok", it) }
        runCurrent()
        assertEquals(DefaultEngineState.Unavailable, assertIs<SearchEngineUiState.Loaded>(okVm.state.value).defaultState)
        searchState.value = Readiness.Partial(SearchSetupState.Failed("err"))
        runCurrent()
        assertNull(assertIs<SearchEngineUiState.Loaded>(okVm.state.value).deleteDescription)
        searchState.value = Readiness.Partial(SearchSetupState.NeedsDefault(SearchSettings(providers = listOf(engine), configuredKeys = setOf("brave"))))
        runCurrent()
        assertEquals(DefaultEngineState.Selectable, assertIs<SearchEngineUiState.Loaded>(okVm.state.value).defaultState)
        searchState.value = Readiness.Ready(SearchPreferences(settings = SearchSettings(providers = listOf(engine), configuredKeys = setOf("brave")), defaultEngine = "brave"))
        runCurrent()
        assertEquals(DefaultEngineState.CurrentDefault, assertIs<SearchEngineUiState.Loaded>(okVm.state.value).defaultState)
    }
}
