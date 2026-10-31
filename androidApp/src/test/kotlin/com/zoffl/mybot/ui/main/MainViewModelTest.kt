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
import com.zoffl.mybot.settings.ProviderSessionState
import com.zoffl.mybot.settings.CredentialStatus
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

    private fun open(search: WebSearch = settings): MainViewModel = MainViewModel(MutableStateFlow(ProjectsState()), MutableStateFlow(ProviderSessionState()), MutableStateFlow(DeviceControlState()), MutableStateFlow(CredentialStatus.Loading), search).also { store.put("main", it) }

    @Test fun savedDefaultLoadsWithoutRequestingTheCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        val model = open()
        assertFalse(model.state.value.showSearchSetup)

        val loaded = model.state.first { it.readiness.search != Readiness.Loading }

        assertFalse(loaded.showSearchSetup)
        assertEquals("free", (loaded.readiness.search as Readiness.Ready).state.defaultEngine)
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
        assertFalse(model.state.value.showSearchSetup)

        release.complete(Unit)

        assertTrue(model.state.first { it.readiness.search != Readiness.Loading }.showSearchSetup)
    }

    @Test fun savingAndDeletingTheDefaultUpdateTheCard() = runTest(dispatcher) {
        val model = open()
        assertTrue(model.state.first { it.readiness.search != Readiness.Loading }.showSearchSetup)

        settings.saveEngine("free", "", true).assertSuccess()

        assertFalse(model.state.first { it.readiness.search is Readiness.Ready }.showSearchSetup)

        settings.deleteEngine("free").assertSuccess()

        assertTrue(model.state.first { it.readiness.search == Readiness.NotSetUp }.showSearchSetup)
    }

    @Test fun failedLoadShowsSetupAndClearsItsErrorAfterRecovery() = runTest(dispatcher) {
        val file = File(directory.root, "search.json").apply { writeText("invalid-json") }
        val model = open()
        val failed = model.state.first { it.searchError != null }
        assertTrue(failed.showSearchSetup)
        assertEquals("Could not load search settings.", failed.searchError)

        file.writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        settings.load().assertSuccess()

        val recovered = model.state.first { it.readiness.search is Readiness.Ready }
        assertFalse(recovered.showSearchSetup)
        assertNull(recovered.searchError)
    }
}
