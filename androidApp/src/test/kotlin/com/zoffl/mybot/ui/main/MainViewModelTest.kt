package com.zoffl.mybot.ui.main

import io.mockk.every


import com.zoffl.mybot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.mockk

import com.zoffl.mybot.fixtures.fixtureMain
import com.zoffl.mybot.fixtures.fixtureReadiness
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.search.StoredWebSearch
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.search.SearchConfiguration
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.AppViewModel
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.SearchSetupState
import kotlin.test.assertIs
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    @get:Rule val directory = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val catalogue = listOf(SearchEngine("free", "Free Engine", false, false))
    private val settings by lazy { StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
            fixtureSearchCatalogue(catalogue)) }

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun open(): MainViewModel {
        val readiness = fixtureReadiness(MutableStateFlow(readyProvider()), MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())),
            MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))), settings.state, dispatcher)
        store.put("app", AppViewModel(readiness, settings))
        return fixtureMain(MutableStateFlow(ProjectsState()), readiness).also { store.put("main", it) }
    }

    private fun searchState(main: MainUiState): SearchState = when (val setup = main.setup) {
        is SetupReady -> Readiness.Ready(setup.search)
        is SetupPartial -> setup.search
    }

    @Test fun loadingWaitsForEverySetupDependencyButNotForMissingConfiguration() = runTest(dispatcher) {
        val setup = SetupPartial(Readiness.NotSetUp, Readiness.NotSetUp, Readiness.NotSetUp, Readiness.NotSetUp, AppPermissionState(emptyList()))
        val provider = MutableStateFlow(setup.provider)
        val device = MutableStateFlow(setup.device)
        val credential = MutableStateFlow(setup.credential)
        val search = MutableStateFlow(setup.search)
        val readiness = fixtureReadiness(provider, device, credential, search, dispatcher)
        val model = fixtureMain(MutableStateFlow(ProjectsState()), readiness).also { store.put("main", it) }
        assertFalse(model.state.value.loading)
        fun <R, P> verifyLoading(dependency: MutableStateFlow<Readiness<R, P>>) {
            dependency.value = Readiness.Loading
            runCurrent()
            assertTrue(model.state.value.loading)
            dependency.value = Readiness.NotSetUp
            runCurrent()
        }
        verifyLoading(provider)
        verifyLoading(device)
        verifyLoading(credential)
        verifyLoading(search)
    }

    @Test fun checkingTheSavedModelUsesTheExistingLoadingState() = runTest(dispatcher) {
        val ready = assertIs<Readiness.Ready<ProviderSessionState>>(readyProvider()).state.catalog
        val unavailable = ready.copy(models = emptyList(), displayModels = emptyList())
        val providerState = MutableStateFlow<ProviderState>(Readiness.Partial(ProviderSetupState(unavailable.copy(refreshing = true))))
        val readiness = fixtureReadiness(providerState, MutableStateFlow(Readiness.NotSetUp),
            MutableStateFlow(Readiness.NotSetUp), MutableStateFlow(Readiness.NotSetUp), dispatcher)
        val model = fixtureMain(MutableStateFlow(ProjectsState()), readiness).also { store.put("main", it) }

        assertTrue(model.state.value.loading)
        assertFalse(model.state.value.showModelSetup)

        providerState.value = Readiness.Partial(ProviderSetupState(unavailable))
        runCurrent()
        assertFalse(model.state.value.loading)
        assertTrue(model.state.value.showModelSetup)

        providerState.value = readyProvider()
        runCurrent()
        assertFalse(model.state.value.showModelSetup)
    }

    @Test fun savedDefaultLoadsFromBundledCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        val model = open()
        assertEquals(Readiness.Loading, searchState(model.state.value))
        assertTrue(model.state.value.loading)

        val loaded = model.state.first { searchState(it) != Readiness.Loading }

        assertIs<SetupReady>(loaded.setup)
        assertFalse(loaded.loading)
        assertEquals("free", assertIs<SetupReady>(loaded.setup).search.defaultEngine)
    }

    @Test fun emptySettingsShowSetupOnlyAfterLoading() = runTest(dispatcher) {
        val model = open()
        assertEquals(Readiness.Loading, searchState(model.state.value))
        assertTrue(model.state.value.loading)

        val loaded = model.state.first { searchState(it) != Readiness.Loading }
        assertIs<SetupPartial>(loaded.setup)
        assertFalse(loaded.loading)
    }

    @Test fun savingAndDeletingTheDefaultUpdateTheCard() = runTest(dispatcher) {
        val model = open()
        assertIs<SetupPartial>(model.state.first { searchState(it) != Readiness.Loading }.setup)

        settings.saveEngine("free", "", true).assertSuccess()

        assertIs<SetupReady>(model.state.first { searchState(it) is Readiness.Ready }.setup)

        settings.deleteEngine("free").assertSuccess()

        assertIs<SetupPartial>(model.state.first { searchState(it) is Readiness.Partial }.setup)
    }

    @Test fun failedLoadShowsSetupAndClearsItsErrorAfterRecovery() = runTest(dispatcher) {
        val file = File(directory.root, "search.json").apply { writeText("invalid-json") }
        val model = open()
        val failed = model.state.first { current ->
            when (val search = searchState(current)) {
                is Readiness.Partial -> search.state.error != null
                is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> false
            }
        }
        assertIs<SetupPartial>(failed.setup)
        assertFalse(failed.loading)
        assertEquals("Could not load search settings.", assertIs<Readiness.Partial<SearchSetupState>>(searchState(failed)).state.error)

        file.writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        settings.load().assertSuccess()

        val recovered = model.state.first { searchState(it) is Readiness.Ready }
        assertIs<SetupReady>(recovered.setup)
        assertEquals("free", assertIs<SetupReady>(recovered.setup).search.defaultEngine)
    }
}
