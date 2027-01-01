package com.zoffl.android.bot.ui.main

import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.fixtures.mockProjects
import com.zoffl.android.bot.fixtures.mockTelemetrySettings
import android.app.Application
import io.mockk.mockk
import com.zoffl.android.bot.fixtures.fixtureMain
import com.zoffl.android.bot.fixtures.fixtureReadiness
import com.zoffl.android.bot.gateway.search.SearchConfiguration
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.search.SearchPreferences
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.ui.readyProvider
import com.zoffl.android.bot.ui.readySearch
import com.zoffl.android.bot.ui.AppViewModel
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.device.DeviceState
import kotlin.test.assertIs
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderSessionState
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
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
        store.put("app", AppViewModel(readiness, settings, permissions, projects, mockTelemetrySettings(), mockAppAnalytics()))
        return fixtureMain(MutableStateFlow(ProjectsState()), readiness, permissions).also { store.put("main", it) }
    }

    @Test fun rendersReadyImmediatelyWhileDependenciesLoadAndSwitchesToSetupWhenIncomplete() = runTest(dispatcher) {
        val provider = MutableStateFlow<ProviderState>(Readiness.Loading)
        val device = MutableStateFlow<DeviceState>(Readiness.Loading)
        val credential = MutableStateFlow<CredentialStatus>(Readiness.Loading)
        val search = MutableStateFlow<SearchState>(Readiness.Loading)
        val readiness = fixtureReadiness(provider, device, credential, search, dispatcher)
        val model = fixtureMain(MutableStateFlow(ProjectsState()), readiness).also { store.put("main", it) }
        assertIs<MainUiState.Ready>(model.state.value)
        fun <R, P> verifyMissingTriggersSetup(
            dependency: MutableStateFlow<Readiness<R, P>>,
            ready: Readiness.Ready<R>,
            checkFlag: (MainUiState.Setup) -> Boolean,
        ) {
            dependency.value = Readiness.NotSetUp
            runCurrent()
            assertTrue(checkFlag(assertIs<MainUiState.Setup>(model.state.value)))
            dependency.value = ready
            runCurrent()
            assertIs<MainUiState.Ready>(model.state.value)
        }
        verifyMissingTriggersSetup(provider, assertIs(readyProvider())) { SetupCardKind.Model in it.cards }
        verifyMissingTriggersSetup(device, Readiness.Ready(DeviceControlState())) { SetupCardKind.DeviceControl in it.cards }
        verifyMissingTriggersSetup(credential, Readiness.Ready(ScreenCredentialState(CredentialKind.None))) { SetupCardKind.ScreenCredential in it.cards }
        verifyMissingTriggersSetup(search, assertIs(readySearch())) { SetupCardKind.Search in it.cards }
    }

    @Test fun refreshingConfiguredDefaultModelStaysReadyUntilRefreshFailsOrModelIsUnavailable() = runTest(dispatcher) {
        val ready = assertIs<Readiness.Ready<ProviderSessionState>>(readyProvider()).state.catalog
        val unavailable = ready.copy(models = emptyList(), displayModels = emptyList())
        val providerState = MutableStateFlow<ProviderState>(Readiness.Partial(ProviderSetupState.NeedsDefault(unavailable.copy(refreshing = true))))
        val readiness = fixtureReadiness(
            providerState,
            MutableStateFlow(Readiness.Ready(DeviceControlState())),
            MutableStateFlow(Readiness.Ready(ScreenCredentialState(CredentialKind.None))),
            MutableStateFlow(readySearch()),
            dispatcher,
        )
        val model = fixtureMain(MutableStateFlow(ProjectsState()), readiness).also { store.put("main", it) }

        assertIs<MainUiState.Ready>(model.state.value)

        providerState.value = Readiness.Partial(ProviderSetupState.Failed(error = UiText.Literal("Provider error")))
        runCurrent()
        val withError = assertIs<MainUiState.Setup>(model.state.value)
        assertTrue(SetupCardKind.Model in withError.cards)
        assertEquals(listOf(UiText.Literal("Provider error")), withError.errors)

        providerState.value = Readiness.Partial(ProviderSetupState.NeedsDefault(unavailable))
        runCurrent()
        assertTrue(SetupCardKind.Model in assertIs<MainUiState.Setup>(model.state.value).cards)

        providerState.value = readyProvider()
        runCurrent()
        assertIs<MainUiState.Ready>(model.state.value)
    }

    @Test fun savedDefaultLoadsFromBundledCatalogueWithoutBlockingReadyState() = runTest(dispatcher) {
        searchStore.write(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")).assertSuccess()
        val model = open()
        assertIs<MainUiState.Ready>(model.state.value)

        runCurrent()

        assertIs<MainUiState.Ready>(model.state.value)
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(settings.state.value).state.defaultEngine)
    }

    @Test fun emptySettingsStartReadyAndShowSetupAfterLoading() = runTest(dispatcher) {
        val model = open()
        assertIs<MainUiState.Ready>(model.state.value)

        val setup = assertIs<MainUiState.Setup>(model.state.first { it is MainUiState.Setup })
        assertTrue(SetupCardKind.Search in setup.cards)
    }

    @Test fun savingAndDeletingTheDefaultUpdateTheCard() = runTest(dispatcher) {
        val model = open()
        assertIs<MainUiState.Setup>(model.state.first { it is MainUiState.Setup })

        settings.saveEngine("free", "", true).assertSuccess()

        assertIs<MainUiState.Ready>(model.state.first { it is MainUiState.Ready })

        settings.deleteEngine("free").assertSuccess()

        assertTrue(SetupCardKind.Search in assertIs<MainUiState.Setup>(model.state.first { it is MainUiState.Setup }).cards)
    }

    @Test fun failedLoadShowsSetupAndClearsItsErrorAfterRecovery() = runTest(dispatcher) {
        File(directory.root, "search.json").apply { writeText("invalid-json") }
        val model = open()
        val failed = assertIs<MainUiState.Setup>(model.state.first { it is MainUiState.Setup && it.errors.isNotEmpty() })
        assertEquals(listOf(UiText.Literal("Could not load search settings.")), failed.errors)

        searchStore.write(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")).assertSuccess()
        settings.load().assertSuccess()

        val recovered = model.state.first { it is MainUiState.Ready }
        assertIs<MainUiState.Ready>(recovered)
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(settings.state.value).state.defaultEngine)
    }
}
