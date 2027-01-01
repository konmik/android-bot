package com.zoffl.android.bot.ui

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.fixtures.fixtureReadiness
import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue
import com.zoffl.android.bot.fixtures.mockProjects
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockSearch
import com.zoffl.android.bot.fixtures.mockTelemetrySettings
import com.zoffl.android.bot.gateway.search.SearchConfiguration
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.readiness.SetupPartial
import com.zoffl.android.bot.stateful.readiness.SetupReadiness
import com.zoffl.android.bot.stateful.readiness.SetupReady
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest {
    @get:Rule val directory = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun readyComponents() = TestComponents(TestComponentState(
        provider = readyProvider(), searchSettings = readySearch(),
        device = Readiness.Ready(DeviceControlState()),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.None))), dispatcher)

    private fun createModel(components: TestComponents, readiness: SetupReadiness = components.readiness, search: StoredWebSearch = mockSearch(components.search)): AppViewModel {
        every { components.permissions.initialize() } just Runs
        val projects = mockProjects(components.sessions).apply { coEvery { initialize() } returns Result.Success(Unit) }
        return AppViewModel(readiness, search, components.permissions, projects, mockTelemetrySettings(), mockAppAnalytics())
    }

    @Test fun initialStateReflectsReadinessBeforeCollectionStarts() = runTest(dispatcher) {
        val components = readyComponents()
        val model = createModel(components)
        store.put("app", model)

        assertEquals(AppUiState.Ready, model.state.value)
    }

    @Test fun sourceReadinessLossBlocksChatBeforeAggregateStateIsPublished() = runTest(dispatcher) {
        val components = readyComponents()
        val model = createModel(components)
        store.put("app", model)
        runCurrent()
        assertEquals(AppUiState.Ready, model.state.value)

        components.device.value = Readiness.NotSetUp

        assertEquals(AppUiState.Ready, model.state.value)
        runCurrent()
        assertEquals(AppUiState.SetupRequired, model.state.value)
    }

    @Test fun rootLoadsPersistedSearchWithoutAHomeOrChatViewModel() = runTest(dispatcher) {
        val searchStore = SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(dispatcher))
        searchStore.write(SearchConfiguration(engines = setOf("fixture"), defaultEngine = "fixture"))
        val components = readyComponents()
        val settings = StoredWebSearch(searchStore, fixtureSearchCatalogue(listOf(SearchEngine("fixture", "Fixture", false, false))), mockDispatchers())
        val readiness = fixtureReadiness(components.providers, components.device, components.credentials, settings.state, dispatcher)
        val model = createModel(components, readiness, settings)
        store.put("app", model)
        assertIs<SetupPartial>(readiness.state.value)
        assertEquals(AppUiState.Ready, model.state.value)

        runCurrent()

        assertEquals("fixture", assertIs<SetupReady>(readiness.state.value).search.defaultEngine)
        assertEquals(AppUiState.Ready, model.state.value)
    }
}
