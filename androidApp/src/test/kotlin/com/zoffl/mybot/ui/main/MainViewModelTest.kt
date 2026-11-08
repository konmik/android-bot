package com.zoffl.mybot.ui.main

import io.mockk.every

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.mockk.mockk
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureMain
import com.zoffl.mybot.fixtures.fixtureReadiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.search.SearchConfiguration
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.ui.readyProvider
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
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.encodeToJsonElement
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
    private val catalogue = listOf(SearchEngine("free", "Free Engine", true, false, false))
    private var requests = 0
    private val settings by lazy { StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
        requests++
        Result.Success(appJson.encodeToJsonElement(catalogue))
    }
            }; request(firstArg<JsonObject>()) } }) }

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun open(search: StoredWebSearch = settings): MainViewModel = fixtureMain(MutableStateFlow(ProjectsState()), fixtureReadiness(MutableStateFlow(readyProvider()), MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())), MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))), search.state, dispatcher), search).also { store.put("main", it) }

    private fun searchState(main: MainUiState): SearchState = when (val setup = main.setup) {
        is SetupReady -> Readiness.Ready(setup.search)
        is SetupPartial -> setup.search
    }

    @Test fun loadingWaitsForEverySetupDependencyButNotForMissingConfiguration() {
        val setup = SetupPartial(Readiness.NotSetUp, Readiness.NotSetUp, Readiness.NotSetUp, Readiness.NotSetUp, AppPermissionState(emptyList()))
        assertFalse(MainUiState(ProjectsState(), setup).loading)
        for (pending in listOf(setup.copy(provider = Readiness.Loading), setup.copy(device = Readiness.Loading),
            setup.copy(credential = Readiness.Loading), setup.copy(search = Readiness.Loading))) {
            assertTrue(MainUiState(ProjectsState(), pending).loading)
        }
    }

    @Test fun savedDefaultLoadsWithoutRequestingTheCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        val model = open()
        assertEquals(Readiness.Loading, searchState(model.state.value))
        assertTrue(model.state.value.loading)

        val loaded = model.state.first { searchState(it) != Readiness.Loading }

        assertIs<SetupReady>(loaded.setup)
        assertFalse(loaded.loading)
        assertEquals("free", assertIs<SetupReady>(loaded.setup).search.defaultEngine)
        assertEquals(0, requests)
    }

    @Test fun emptySettingsShowSetupOnlyAfterLoading() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers {
            entered.complete(Unit)
            release.await()
            emptyMap()
        }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers { error("Loading preferences must not request a catalogue") }
            }; request(firstArg<JsonObject>()) } })
        val model = open(pending)
        entered.await()
        assertEquals(Readiness.Loading, searchState(model.state.value))
        assertTrue(model.state.value.loading)

        release.complete(Unit)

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
