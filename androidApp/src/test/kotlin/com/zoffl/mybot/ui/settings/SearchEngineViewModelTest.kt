package com.zoffl.mybot.ui.settings

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureSearchCatalogue
import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.ui.settings.search.SearchScreenState
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchEngineViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(
        SearchEngine("free", "Free", false, false),
        SearchEngine("keyed", "Keyed", true, true),
        SearchEngine("optional", "Optional", true, false),
    )
    private val search by lazy {
        StoredWebSearch(
            SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
            fixtureSearchCatalogue(catalogue),
        )
    }

    @Test fun componentChangesUpdateEngineMetadataWithoutReplacingLoadedDefaults() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            search.saveEngine("free", "", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", true)
            store.put("editor", model)
            model.state.first { !it.loading }

            search.saveEngine("optional", "stored elsewhere", true).assertSuccess()

            val updated = model.state.first { it.defaultEngine == "optional" }
            assertEquals(setOf("free", "optional"), updated.engineIds)
            assertEquals("", updated.savedKey)
            assertFalse(updated.savedDefault)

            search.deleteEngine("optional").assertSuccess()

            val removed = model.state.first { it.defaultEngine == "free" && it.engineIds == setOf("free") }
            assertFalse(removed.loading)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun failedSavePreservesStoredKeyAndSaveAndDeletePersistChanges() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            search.saveEngine("free", "", true).assertSuccess()
            search.saveEngine("keyed", "original", false).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.loading }
            assertEquals("original", model.state.value.savedKey)

            File(directory.root, "search.json.tmp").mkdir()
            assertEquals("Could not save search engine settings.", model.save("discarded", false).assertFailure())
            assertEquals("original", search.readApiKey("keyed").assertSuccess())
            File(directory.root, "search.json.tmp").delete()

            model.save("new-key", true).assertSuccess()
            assertEquals("keyed", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
            assertEquals("new-key", search.readApiKey("keyed").assertSuccess())
            assertEquals("", model.state.first { it.savedKey == "" }.savedKey)

            val edit = fixtureSearchEngine(search, "keyed", false)
            store.put("edit", edit)
            edit.state.first { !it.loading }
            edit.delete().assertSuccess()
            assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
            assertEquals("", search.readApiKey("keyed").assertSuccess())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun reenteredCatalogueUsesLoadedSettingsImmediately() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val list = SearchViewModel(search)
            store.put("list", list)
            val loaded = list.state.first { it is SearchScreenState.Loaded }
            assertTrue(assertIs<SearchScreenState.Loaded>(loaded).engines.isEmpty())
            val picker = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
            store.put("picker", picker)
            picker.state.first { !it.busy }
            store.clear()
            val reenteredList = SearchViewModel(search)
            store.put("list-again", reenteredList)
            val reenteredPicker = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
            store.put("picker-again", reenteredPicker)
            assertTrue(reenteredList.state.value is SearchScreenState.Loaded)
            val pickerState = reenteredPicker.state.first { !it.busy }
            assertEquals(catalogue, pickerState.engines)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun failedMutationKeepsSavedSettingsAndTheBundledCatalogueAvailable() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            File(directory.root, "search.json").writeText("""{"engines":["free"],"apiKeys":{},"defaultEngine":"free"}""")
            search.saveEngine("keyed", "", true).assertFailure()
            assertEquals(listOf(catalogue.first()), assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.settings.providers)
            val picker = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
            store.put("picker", picker)
            assertEquals(catalogue.drop(1), picker.state.first { !it.busy }.engines)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun anUnavailableEngineShowsAnErrorAndCannotBeSaved() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            val model = fixtureSearchEngine(search, "removed", false)
            store.put("editor", model)
            model.state.first { !it.loading }
            assertEquals("This search engine is unavailable.", model.state.value.loadError)
            model.save("any", false).assertFailure()
            assertNull(model.state.value.engine)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun reopeningEditorReadsPreferencesAfterTheyBecomeReadable() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val settings = File(directory.root, "search.json")
        settings.writeText("invalid JSON")
        try {
            val model = fixtureSearchEngine(search, "free", false)
            store.put("editor", model)
            model.state.first { !it.loading }
            assertNotNull(model.state.value.loadError)
            assertNull(model.state.value.engine)
            settings.writeText("""{"engines":["free"],"apiKeys":{},"defaultEngine":"free"}""")
            val reopened = fixtureSearchEngine(search, "free", false)
            store.put("editor", reopened)
            val ready = reopened.state.first { !it.loading }
            assertEquals("free", ready.engine?.id)
            assertEquals("", ready.savedKey)
            assertTrue(ready.savedDefault)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun loadingBlocksSaveAndDelete() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val loading = MutableStateFlow<SearchState>(Readiness.Loading)
        val source = mockk<StoredWebSearch> {
            every { state } returns loading
            coEvery { load() } coAnswers { awaitCancellation() }
        }
        try {
            val model = fixtureSearchEngine(source, "keyed", false)
            store.put("editor", model)
            model.save("ignored", true).assertFailure()
            model.delete().assertFailure()
            assertTrue(model.state.value.loading)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test fun cataloguePickerReportsErrorWhenSettingsAreUnreadable() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val settings = File(directory.root, "search.json")
        settings.writeText("invalid JSON")
        try {
            val model = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
            store.put("picker", model)
            model.state.first { !it.busy }
            assertEquals("Could not load search engines.", model.state.value.message)
            assertFalse(model.state.value.busy)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
}
