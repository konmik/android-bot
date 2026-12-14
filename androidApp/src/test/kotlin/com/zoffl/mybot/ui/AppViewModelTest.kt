package com.zoffl.mybot.ui

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureReadiness
import com.zoffl.mybot.fixtures.fixtureSearchCatalogue
import com.zoffl.mybot.fixtures.mockSearch
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.search.SearchConfiguration
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.util.appJson
import io.mockk.every
import io.mockk.mockk
import java.io.File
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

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

    @Test fun initialStateReflectsReadinessBeforeCollectionStarts() = runTest(dispatcher) {
        val components = readyComponents()
        val model = AppViewModel(components.readiness, mockSearch(components.search))
        store.put("app", model)

        assertEquals(AppUiState(canOpenChat = true), model.state.value)
    }

    @Test fun sourceReadinessLossBlocksChatBeforeAggregateStateIsPublished() = runTest(dispatcher) {
        val components = readyComponents()
        val model = AppViewModel(components.readiness, mockSearch(components.search))
        store.put("app", model)
        runCurrent()
        assertTrue(model.canOpenChat())
        assertEquals(AppUiState(canOpenChat = true), model.state.value)

        components.device.value = Readiness.NotSetUp

        assertEquals(AppUiState(canOpenChat = true), model.state.value)
        assertFalse(model.canOpenChat())
        runCurrent()
        assertEquals(AppUiState(), model.state.value)
    }

    @Test fun rootLoadsPersistedSearchWithoutAHomeOrChatViewModel() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText(appJson.encodeToString(
            SearchConfiguration(engines = setOf("fixture"), defaultEngine = "fixture")))
        val components = readyComponents()
        val settings = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
            fixtureSearchCatalogue(listOf(SearchEngine("fixture", "Fixture", false, false))))
        val readiness = fixtureReadiness(components.providers, components.device, components.credentials, settings.state, dispatcher)
        val model = AppViewModel(readiness, settings)
        store.put("app", model)
        assertFalse(model.canOpenChat())

        runCurrent()

        assertEquals("fixture", assertIs<SetupReady>(readiness.state.value).search.defaultEngine)
        assertEquals(AppUiState(canOpenChat = true), model.state.value)
        assertTrue(model.canOpenChat())
    }
}
