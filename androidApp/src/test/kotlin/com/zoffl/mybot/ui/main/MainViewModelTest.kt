package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.search.SearchConfiguration
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialState
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.device.DeviceState
import com.zoffl.mybot.search.SearchState
import com.zoffl.mybot.search.SearchSetupState
import kotlin.test.assertIs
import com.zoffl.mybot.readiness.Readiness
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest {
    @get:Rule val directory = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val catalogue = listOf(SearchEngine("free", "Free Engine", true, false, false))
    private var requests = 0
    private val settings by lazy { WebSearch(directory.root, dispatcher, { catalogue.associate { it.id to it.displayName } }) {
        requests++
        Result.Success(appJson.encodeToJsonElement(catalogue))
    } }

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun open(search: WebSearch = settings): MainViewModel = MainViewModel(MutableStateFlow(ProjectsState()), MutableStateFlow(readyProvider()), MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())), MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))), search).also { store.put("main", it) }

    private fun searchState(main: MainState): SearchState = when (main) {
        is Readiness.Ready -> Readiness.Ready(main.state.setup.search)
        is Readiness.Partial -> main.state.setup.search
        Readiness.Loading -> Readiness.Loading
        Readiness.NotSetUp -> Readiness.NotSetUp
    }

    @Test fun savedDefaultLoadsWithoutRequestingTheCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        val model = open()
        assertEquals(Readiness.Loading, searchState(model.state.value))

        val loaded = model.state.first { searchState(it) != Readiness.Loading }

        assertIs<Readiness.Ready<MainUiState>>(loaded)
        assertEquals("free", assertIs<Readiness.Ready<MainUiState>>(loaded).state.setup.search.defaultEngine)
        assertEquals(0, requests)
    }

    @Test fun emptySettingsShowSetupOnlyAfterLoading() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = WebSearch(directory.root, dispatcher, {
            entered.complete(Unit)
            release.await()
            emptyMap()
        }) { error("Loading preferences must not request a catalogue") }
        val model = open(pending)
        entered.await()
        assertEquals(Readiness.Loading, searchState(model.state.value))

        release.complete(Unit)

        assertIs<Readiness.Partial<MainSetupState>>(model.state.first { searchState(it) != Readiness.Loading })
    }

    @Test fun savingAndDeletingTheDefaultUpdateTheCard() = runTest(dispatcher) {
        val model = open()
        assertIs<Readiness.Partial<MainSetupState>>(model.state.first { searchState(it) != Readiness.Loading })

        settings.saveEngine("free", "", true).assertSuccess()

        assertIs<Readiness.Ready<MainUiState>>(model.state.first { searchState(it) is Readiness.Ready })

        settings.deleteEngine("free").assertSuccess()

        assertIs<Readiness.Partial<MainSetupState>>(model.state.first { searchState(it) is Readiness.Partial })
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
        assertIs<Readiness.Partial<MainSetupState>>(failed)
        assertEquals("Could not load search settings.", assertIs<Readiness.Partial<SearchSetupState>>(searchState(failed)).state.error)

        file.writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        settings.load().assertSuccess()

        val recovered = model.state.first { searchState(it) is Readiness.Ready }
        assertIs<Readiness.Ready<MainUiState>>(recovered)
        assertEquals("free", assertIs<Readiness.Ready<MainUiState>>(recovered).state.setup.search.defaultEngine)
    }
}
