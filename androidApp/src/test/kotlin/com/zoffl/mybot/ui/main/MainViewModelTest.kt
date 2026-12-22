package com.zoffl.mybot.ui.main

import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.mockDispatchers
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import com.zoffl.mybot.fixtures.fixtureSearchCatalogue
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.fixtures.mockProjects
import android.app.Application
import io.mockk.mockk
import com.zoffl.mybot.fixtures.fixtureMain
import com.zoffl.mybot.fixtures.fixtureReadiness
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.search.SearchConfiguration
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.StoredWebSearch
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.AppViewModel
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.device.DeviceState
import kotlin.test.assertIs
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.settings.ProviderSessionState
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.Result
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
    private val searchStore by lazy {
        SearchSettingsStore(
            mockk<Application> {
                every { noBackupFilesDir } returns directory.root
                every { getString(R.string.search_settings_error_load) } returns "Could not load search settings."
                every { getString(R.string.search_settings_error_save) } returns "Could not save search engine settings."
            },
            mockDispatchers(dispatcher),
        )
    }
    private val settings by lazy { StoredWebSearch(searchStore, fixtureSearchCatalogue(catalogue), mockDispatchers()) }

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun open(): MainViewModel {
        val permissions = mockPermissions().apply { every { initialize() } just Runs }
        val projects = mockProjects(MutableStateFlow(ProjectChatsState())).apply { coEvery { initialize() } returns Result.Success(Unit) }
        val readiness = fixtureReadiness(MutableStateFlow(readyProvider()), MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())),
            MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))), settings.state, dispatcher, permissions)
        store.put("app", AppViewModel(readiness, settings, permissions, projects))
        return fixtureMain(MutableStateFlow(ProjectsState()), readiness, permissions).also { store.put("main", it) }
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
        assertFalse(assertIs<MainUiState.Setup>(model.state.value).showModelSetup)

        providerState.value = Readiness.Partial(ProviderSetupState(unavailable))
        runCurrent()
        assertFalse(model.state.value.loading)
        assertTrue(assertIs<MainUiState.Setup>(model.state.value).showModelSetup)

        providerState.value = readyProvider()
        runCurrent()
        assertFalse(assertIs<MainUiState.Setup>(model.state.value).showModelSetup)
    }

    @Test fun savedDefaultLoadsFromBundledCatalogue() = runTest(dispatcher) {
        searchStore.write(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")).assertSuccess()
        val model = open()
        assertTrue(model.state.value.loading)

        val loaded = model.state.first { !it.loading }

        assertIs<MainUiState.Ready>(loaded)
        assertFalse(loaded.loading)
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(settings.state.value).state.defaultEngine)
    }

    @Test fun emptySettingsShowSetupOnlyAfterLoading() = runTest(dispatcher) {
        val model = open()
        assertTrue(model.state.value.loading)

        val loaded = model.state.first { !it.loading }
        val setup = assertIs<MainUiState.Setup>(loaded)
        assertTrue(setup.showSearchSetup)
        assertFalse(loaded.loading)
    }

    @Test fun savingAndDeletingTheDefaultUpdateTheCard() = runTest(dispatcher) {
        val model = open()
        assertIs<MainUiState.Setup>(model.state.first { !it.loading })

        settings.saveEngine("free", "", true).assertSuccess()

        assertIs<MainUiState.Ready>(model.state.first { it is MainUiState.Ready })

        settings.deleteEngine("free").assertSuccess()

        assertTrue(assertIs<MainUiState.Setup>(model.state.first { it is MainUiState.Setup }).showSearchSetup)
    }

    @Test fun failedLoadShowsSetupAndClearsItsErrorAfterRecovery() = runTest(dispatcher) {
        val file = File(directory.root, "search.json").apply { writeText("invalid-json") }
        val model = open()
        val failed = assertIs<MainUiState.Setup>(model.state.first { it is MainUiState.Setup && it.searchSetupError != null })
        assertFalse(failed.loading)
        assertEquals("Could not load search settings.", failed.searchSetupError)

        searchStore.write(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")).assertSuccess()
        settings.load().assertSuccess()

        val recovered = model.state.first { it is MainUiState.Ready }
        assertIs<MainUiState.Ready>(recovered)
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(settings.state.value).state.defaultEngine)
    }
}
