package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.search.SearchConfiguration
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.AppStateService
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
    private val service = AppStateService()
    private val catalogue = listOf(SearchEngine("free", "Free Engine", true, false, false))
    private var requests = 0
    private val settings by lazy { WebSearch(directory.root, service, dispatcher, { catalogue.associate { it.id to it.displayName } }) {
        requests++
        Result.Success(appJson.encodeToJsonElement(catalogue))
    } }

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { store.clear(); Dispatchers.resetMain() }

    private fun open(search: WebSearch = settings): MainViewModel = MainViewModel(service, search).also { store.put("main", it) }

    @Test fun savedDefaultLoadsWithoutRequestingTheCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        val model = open()
        assertFalse(model.state.value.showSearchSetup)

        val loaded = model.state.first { it.appState.searchSettings.loaded }

        assertFalse(loaded.showSearchSetup)
        assertEquals("free", loaded.appState.searchSettings.defaultEngine)
        assertEquals(0, requests)
    }

    @Test fun emptySettingsShowSetupOnlyAfterLoading() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pending = WebSearch(directory.root, service, dispatcher, {
            entered.complete(Unit)
            release.await()
            emptyMap()
        }) { error("Loading preferences must not request a catalogue") }
        val model = open(pending)
        entered.await()
        assertFalse(model.state.value.showSearchSetup)

        release.complete(Unit)

        assertTrue(model.state.first { it.appState.searchSettings.loaded }.showSearchSetup)
    }

    @Test fun savingAndDeletingTheDefaultUpdateTheCard() = runTest(dispatcher) {
        val model = open()
        assertTrue(model.state.first { it.appState.searchSettings.loaded }.showSearchSetup)

        settings.saveEngine("free", "", true).assertSuccess()

        assertFalse(model.state.first { it.appState.searchSettings.defaultEngine == "free" }.showSearchSetup)

        settings.deleteEngine("free").assertSuccess()

        assertTrue(model.state.first { it.appState.searchSettings.defaultEngine == null }.showSearchSetup)
    }

    @Test fun failedLoadShowsSetupAndClearsItsErrorAfterRecovery() = runTest(dispatcher) {
        val file = File(directory.root, "search.json").apply { writeText("invalid-json") }
        val model = open()
        val failed = model.state.first { it.searchError != null }
        assertTrue(failed.showSearchSetup)
        assertEquals("Could not load search settings.", failed.searchError)

        file.writeText(appJson.encodeToString(SearchConfiguration(engines = setOf("free"), defaultEngine = "free")))
        settings.load().assertSuccess()

        val recovered = model.state.first { it.appState.searchSettings.loaded }
        assertFalse(recovered.showSearchSetup)
        assertNull(recovered.searchError)
    }
}
