package com.zoffl.mybot.ui.settings

import io.mockk.every


import com.zoffl.mybot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.mockk
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.awaitCancellation
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class SearchEngineViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(SearchEngine("free", "Free", true, false, false), SearchEngine("keyed", "Keyed", false, true, true),
        SearchEngine("optional", "Optional", false, true, false))
    private val search by lazy { StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            fixtureSearchCatalogue(catalogue)) }

    @Test fun componentChangesUpdateEngineMetadataWithoutReplacingTheOpenDraft() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            search.saveEngine("free", "", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", true)
            store.put("editor", model)
            model.state.first { !it.busy }
            model.editKey("unsaved draft")
            model.selectDefault(true)

            search.saveEngine("optional", "stored elsewhere", true).assertSuccess()

            val updated = model.state.first { it.defaultEngine == "optional" }
            assertEquals(setOf("free", "optional"), updated.engineIds)
            assertEquals("Optional", updated.engineNames["optional"])
            assertEquals("unsaved draft", updated.apiKey)
            assertEquals("", updated.savedKey)
            assertTrue(updated.useAsDefault)
            assertFalse(updated.savedDefault)
            assertTrue(updated.hasChanges)

            search.deleteEngine("optional").assertSuccess()

            val removed = model.state.first { it.defaultEngine == "free" && it.engineIds == setOf("free") }
            assertEquals("unsaved draft", removed.apiKey)
            assertTrue(removed.useAsDefault)
            assertEquals(SearchEnginePhase.Editing, removed.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun backCanLeaveWhileSettingsAreLoading() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val requested = CompletableDeferred<Unit>()
        val loading = MutableStateFlow<SearchState>(Readiness.Loading)
        val pending = mockk<StoredWebSearch> {
            every { state } returns loading
            coEvery { load() } coAnswers {
                requested.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            val model = fixtureSearchEngine(pending, "keyed", true)
            store.put("loading-editor", model)
            requested.await()
            var back = 0
            model.requestBack { back++ }
            assertEquals(1, back)
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
            assertEquals(SearchEnginePhase.Loading, model.state.value.phase)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun backCannotLeaveAnUnfinishedSave() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = fixtureSearchEngine(search, "keyed", true)
            store.put("saving-editor", model)
            model.state.first { !it.busy }
            model.editKey("new-key")
            model.save()
            var back = 0
            model.requestBack { back++ }
            assertEquals(0, back)
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
            assertEquals(SearchEnginePhase.Saving, model.state.first { it.phase == SearchEnginePhase.Saving }.phase)
            model.state.first { it.phase == SearchEnginePhase.Completed }
            assertEquals("new-key", search.readApiKey("keyed").assertSuccess())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun savedKeyIsEditableButDiscardAndFailedSavePreserveStoredKey() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            search.saveEngine("keyed", "original", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }
            assertEquals("original", model.state.value.apiKey)
            assertFalse(model.state.value.keyVisible)
            model.editKey("discarded")
            var back = 0
            model.requestBack { back++ }
            runCurrent()
            assertEquals(SearchEngineDialog.Discard, model.state.value.dialog)
            assertEquals(0, back)
            model.dismissDialog()
            runCurrent()
            assertEquals("discarded", model.state.value.apiKey)
            File(directory.root, "search.json.tmp").mkdir()
            model.save()
            model.state.first { !it.busy && it.message != null }
            assertEquals("original", search.readApiKey("keyed").assertSuccess())
            assertEquals("discarded", model.state.value.apiKey)
            assertEquals("Could not save search engine settings.", model.state.value.message)
            model.discard { back++ }
            runCurrent()
            assertEquals(1, back)
            assertEquals("", model.state.value.apiKey)
            assertEquals("original", search.readApiKey("keyed").assertSuccess())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun savePublishesDefaultAndKeyTogetherAndDeleteNeedsConfirmation() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            search.saveEngine("free", "", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", true)
            store.put("addition", model)
            model.state.first { !it.busy }
            model.editKey("new-key")
            model.selectDefault(true)
            model.save()
            model.state.first { it.phase == SearchEnginePhase.Completed }
            assertEquals("keyed", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
            assertEquals("new-key", search.readApiKey("keyed").assertSuccess())
            assertEquals("", model.state.value.apiKey)
            val edit = fixtureSearchEngine(search, "keyed", false)
            store.put("edit", edit)
            edit.state.first { !it.busy }
            edit.delete()
            assertEquals(SearchEnginePhase.Editing, edit.state.value.phase)
            search.load().assertSuccess()
            assertTrue("keyed" in assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.settings.engines)
            edit.requestDelete()
            runCurrent()
            assertEquals(SearchEngineDialog.Delete("Keyed"), edit.state.value.dialog)
            edit.dismissDialog()
            search.load().assertSuccess()
            assertTrue("keyed" in assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.settings.engines)
            edit.requestDelete()
            edit.delete()
            edit.state.first { it.phase == SearchEnginePhase.Completed }
            assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
            assertEquals("", search.readApiKey("keyed").assertSuccess())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun completedSaveRemainsAvailableUntilTheResumedHostConsumesIt() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = fixtureSearchEngine(search, "keyed", true)
            store.put("retained-editor", model)
            model.state.first { !it.busy }
            model.editKey("retained-key")
            model.save()
            model.state.first { it.phase == SearchEnginePhase.Completed }
            assertEquals("retained-key", search.readApiKey("keyed").assertSuccess())
            assertEquals("", model.state.value.apiKey)
            assertEquals("", model.state.value.savedKey)
            assertEquals(SearchEnginePhase.Completed, model.state.value.phase)
            model.consumeCompletion()
            runCurrent()
            assertEquals(SearchEnginePhase.Editing, model.state.value.phase)
            model.consumeCompletion()
            runCurrent()
            assertEquals(SearchEnginePhase.Editing, model.state.value.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun reenteredCatalogueUsesLoadedSettingsImmediately() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val list = SearchViewModel(search)
            store.put("list", list)
            list.state.first { it != Readiness.Loading }
            assertNotNull(assertIs<Readiness.Partial<SearchSetupState>>(list.state.value).state.settings)
            val picker = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue), dispatcher)
            store.put("picker", picker)
            picker.state.first { !it.busy }
            store.clear()
            val reenteredList = SearchViewModel(search)
            store.put("list-again", reenteredList)
            val reenteredPicker = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue), dispatcher)
            store.put("picker-again", reenteredPicker)
            assertTrue(reenteredList.state.value is Readiness.Partial)
            val pickerState = reenteredPicker.state.first { !it.busy }
            assertEquals(catalogue, pickerState.providers)
            assertNotNull(assertIs<Readiness.Partial<SearchSetupState>>(pickerState.search).state.settings)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun failedMutationKeepsSavedSettingsAndTheBundledCatalogueAvailable() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            File(directory.root, "search.json").writeText("""{"engines":["free"],"apiKeys":{},"defaultEngine":"free"}""")
            search.saveEngine("keyed", "", true).assertFailure()
            assertEquals(listOf(catalogue.first()), assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.settings.providers)
            val picker = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue), dispatcher)
            store.put("picker", picker)
            picker.state.first { !it.busy }
            assertEquals(setOf("free"), assertIs<Readiness.Ready<SearchPreferences>>(picker.state.value.search).state.settings.engines)
            assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(picker.state.value.search).state.defaultEngine)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun anUnavailableEngineShowsAnErrorAndCannotBeSaved() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            val model = fixtureSearchEngine(search, "removed", false)
            store.put("editor", model)
            model.state.first { !it.busy }
            assertEquals("This search engine is unavailable.", model.state.value.message)
            model.save()
            runCurrent()
            assertEquals(SearchEnginePhase.Editing, model.state.value.phase)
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
            model.state.first { !it.busy }
            assertNotNull(model.state.value.message)
            assertNull(model.state.value.engine)
            settings.writeText("""{"engines":["free"],"apiKeys":{},"defaultEngine":"free"}""")
            val reopened = fixtureSearchEngine(search, "free", false)
            store.put("editor", reopened)
            val ready = reopened.state.first { !it.busy }
            assertEquals("free", ready.engine?.id)
            assertEquals("", ready.apiKey)
            assertTrue(ready.savedDefault)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun loadingBlocksEditsAndDeletionButDoesNotRetainAHiddenKey() = runTest(dispatcher) {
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
            runCurrent()
            model.editKey("ignored")
            model.selectDefault(true)
            model.requestDelete()
            model.delete()
            assertEquals("", model.state.value.apiKey)
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
            model.revealKey()
            runCurrent()
            assertTrue(model.state.value.keyVisible)
            model.revealKey()
            runCurrent()
            assertFalse(model.state.value.keyVisible)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun cataloguePickerKeepsTheSettingsErrorWhenFiltering() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val settings = File(directory.root, "search.json")
        settings.writeText("invalid JSON")
        try {
            val model = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue), dispatcher)
            store.put("picker", model)
            model.state.first { !it.busy }
            assertEquals("Could not load search engines.", model.state.value.message)
            settings.writeText("{}")
            model.editQuery("optional")
            runCurrent()
            assertEquals("optional", model.state.value.query)
            assertEquals("Could not load search engines.", model.state.value.message)
            assertFalse(model.state.value.busy)
        } finally { store.clear(); Dispatchers.resetMain() }
    }


}
