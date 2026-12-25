package com.zoffl.android.bot.ui.settings

import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue
import com.zoffl.android.bot.fixtures.fixtureSearchEngine
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.SearchPreferences
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.ui.settings.search.SearchScreenState
import com.zoffl.android.bot.ui.settings.search.SearchViewModel
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueUiState
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.android.bot.ui.settings.searchengine.DefaultEngineState
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.android.bot.util.UiText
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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
            SearchSettingsStore(mockk<Application> {
                every { noBackupFilesDir } returns directory.root
                every { getString(R.string.search_settings_error_load) } returns "Could not load search settings."
                every { getString(R.string.search_settings_error_save) } returns "Could not save search engine settings."
            }, mockDispatchers(dispatcher)),
            fixtureSearchCatalogue(catalogue),
        mockDispatchers(),
        )
    }

    @Test fun componentChangesUpdateEngineMetadataWithoutReplacingLoadedDefaults() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            search.saveEngine("free", "", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", true)
            store.put("editor", model)
            val initial = assertIs<SearchEngineUiState.Loaded>(model.state.first { it is SearchEngineUiState.Loaded })
            assertEquals(DefaultEngineState.Selectable, initial.defaultState)
            assertEquals("", initial.savedKey)

            search.deleteEngine("free").assertSuccess()

            val firstEngine = assertIs<SearchEngineUiState.Loaded>(
                model.state.first { it is SearchEngineUiState.Loaded && it.defaultState == DefaultEngineState.FirstEngine }
            )
            assertEquals("", firstEngine.savedKey)

            search.saveEngine("optional", "stored elsewhere", true).assertSuccess()

            val selectable = assertIs<SearchEngineUiState.Loaded>(
                model.state.first { it is SearchEngineUiState.Loaded && it.defaultState == DefaultEngineState.Selectable }
            )
            assertEquals("", selectable.savedKey)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun failedSavePreservesStoredKeyAndSaveAndDeletePersistChanges() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            search.saveEngine("free", "", true).assertSuccess()
            search.saveEngine("keyed", "original", false).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            val initial = assertIs<SearchEngineUiState.Loaded>(model.state.first { it is SearchEngineUiState.Loaded })
            assertEquals("original", initial.savedKey)

            File(directory.root, "search.json.tmp").mkdir()
            assertEquals(UiText.Literal("Could not save search engine settings."), model.save("discarded", false).assertFailure())
            assertEquals("original", search.loadEngine("keyed").assertSuccess().apiKey)
            File(directory.root, "search.json.tmp").delete()

            model.save("new-key", true).assertSuccess()
            assertEquals("keyed", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
            assertEquals("new-key", search.loadEngine("keyed").assertSuccess().apiKey)
            assertEquals("", assertIs<SearchEngineUiState.Loaded>(model.state.first { it is SearchEngineUiState.Loaded && it.savedKey == "" }).savedKey)

            val edit = fixtureSearchEngine(search, "keyed", false)
            store.put("edit", edit)
            edit.state.first { it is SearchEngineUiState.Loaded }
            edit.delete().assertSuccess()
            assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
            assertEquals("", search.loadEngine("keyed").assertSuccess().apiKey)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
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
            picker.state.first { it is SearchCatalogueUiState.Loaded }
            store.clear()
            val reenteredList = SearchViewModel(search)
            store.put("list-again", reenteredList)
            val reenteredPicker = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
            store.put("picker-again", reenteredPicker)
            assertTrue(reenteredList.state.value is SearchScreenState.Loaded)
            val pickerState = assertIs<SearchCatalogueUiState.Loaded>(reenteredPicker.state.first { it is SearchCatalogueUiState.Loaded })
            assertEquals(catalogue.map { it.id }, pickerState.rows.map { it.id })
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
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
            assertEquals(catalogue.drop(1).map { it.id }, assertIs<SearchCatalogueUiState.Loaded>(picker.state.first { it is SearchCatalogueUiState.Loaded }).rows.map { it.id })
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun anUnavailableEngineShowsAnErrorAndCannotBeSaved() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            val model = fixtureSearchEngine(search, "removed", false)
            store.put("editor", model)
            val failed = assertIs<SearchEngineUiState.Failed>(model.state.first { it !is SearchEngineUiState.Loading })
            assertEquals(UiText.Resource(R.string.search_engine_error_unavailable), failed.error)
            model.save("any", false).assertFailure()
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun reopeningEditorReadsPreferencesAfterTheyBecomeReadable() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val settings = File(directory.root, "search.json")
        settings.writeText("invalid JSON")
        try {
            val model = fixtureSearchEngine(search, "free", false)
            store.put("editor", model)
            assertIs<SearchEngineUiState.Failed>(model.state.first { it !is SearchEngineUiState.Loading })
            settings.writeText("""{"engines":["free"],"apiKeys":{},"defaultEngine":"free"}""")
            val reopened = fixtureSearchEngine(search, "free", false)
            store.put("editor", reopened)
            val ready = assertIs<SearchEngineUiState.Loaded>(reopened.state.first { it !is SearchEngineUiState.Loading })
            assertEquals("free", ready.engine.id)
            assertEquals("", ready.savedKey)
            assertEquals(DefaultEngineState.CurrentDefault, ready.defaultState)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun loadingStaysInLoadingStateWhileSettingsLoadSuspends() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val loading = MutableStateFlow<SearchState>(Readiness.Loading)
        val source = mockk<StoredWebSearch> {
            every { state } returns loading
            coEvery { loadEngine(any()) } coAnswers { awaitCancellation() }
        }
        try {
            val model = fixtureSearchEngine(source, "keyed", false)
            store.put("editor", model)
            assertEquals(SearchEngineUiState.Loading, model.state.value)
        } finally {
            store.clear()
            runCurrent()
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
            val failed = assertIs<SearchCatalogueUiState.Failed>(model.state.first { it !is SearchCatalogueUiState.Loading })
            assertEquals(UiText.Resource(R.string.search_catalogue_error_load), failed.message)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
