package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.serialization.json.JsonElement

@OptIn(ExperimentalCoroutinesApi::class)
class SearchEngineViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(SearchEngine("free", "Free", true, false, false), SearchEngine("keyed", "Keyed", false, true, true),
        SearchEngine("optional", "Optional", false, true, false))
    private val service = AppStateService()
    private val search by lazy { WebSearch(directory.root, service, dispatcher, { catalogue.associate { it.id to it.displayName } }) { Result.Success(appJson.encodeToJsonElement(catalogue)) } }

    @Test fun backCanLeaveWhileTheCatalogueIsLoading() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val requested = CompletableDeferred<Unit>()
        val response = CompletableDeferred<JsonElement>()
        val pending = WebSearch(directory.root, service, dispatcher, { catalogue.associate { it.id to it.displayName } }) {
            requested.complete(Unit)
            Result.Success(response.await())
        }
        try {
            val model = SearchEngineViewModel(pending, "keyed", true)
            store.put("loading-editor", model)
            requested.await()
            var back = 0
            model.requestBack { back++ }
            assertEquals(1, back)
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
            assertFalse(response.isCompleted)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun backCannotLeaveAnUnfinishedSave() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = SearchEngineViewModel(search, "keyed", true)
            store.put("saving-editor", model)
            model.state.first { !it.busy }
            model.editKey("new-key")
            model.save()
            var back = 0
            model.requestBack { back++ }
            assertEquals(0, back)
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
            assertEquals(SearchEnginePhase.Saving, model.state.value.phase)
            model.state.first { it.phase == SearchEnginePhase.Completed }
            assertEquals("new-key", search.readApiKey("keyed").assertSuccess())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun savedKeyIsEditableButDiscardAndFailedSavePreserveStoredKey() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            search.saveEngine("keyed", "original", true).assertSuccess()
            val model = SearchEngineViewModel(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }
            assertEquals("original", model.state.value.apiKey)
            assertFalse(model.state.value.keyVisible)
            model.editKey("discarded")
            var back = 0
            model.requestBack { back++ }
            assertEquals(SearchEngineDialog.Discard, model.state.value.dialog)
            assertEquals(0, back)
            model.dismissDialog()
            assertEquals("discarded", model.state.value.apiKey)
            File(directory.root, "search.json.tmp").mkdir()
            model.save()
            model.state.first { !it.busy }
            assertEquals("original", search.readApiKey("keyed").assertSuccess())
            assertEquals("discarded", model.state.value.apiKey)
            assertEquals("Could not save search engine settings.", model.state.value.message)
            model.discard { back++ }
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
            val model = SearchEngineViewModel(search, "keyed", true)
            store.put("addition", model)
            model.state.first { !it.busy }
            model.editKey("new-key")
            model.selectDefault(true)
            model.save()
            model.state.first { it.phase == SearchEnginePhase.Completed }
            assertEquals("keyed", service.state.value.searchSettings.defaultEngine)
            assertEquals("new-key", search.readApiKey("keyed").assertSuccess())
            assertEquals("", model.state.value.apiKey)
            val edit = SearchEngineViewModel(search, "keyed", false)
            store.put("edit", edit)
            edit.state.first { !it.busy }
            edit.delete()
            assertEquals(SearchEnginePhase.Editing, edit.state.value.phase)
            assertTrue("keyed" in search.load().assertSuccess().engines)
            edit.requestDelete()
            assertEquals(SearchEngineDialog.Delete, edit.state.value.dialog)
            edit.dismissDialog()
            assertTrue("keyed" in search.load().assertSuccess().engines)
            edit.requestDelete()
            edit.delete()
            edit.state.first { it.phase == SearchEnginePhase.Completed }
            assertEquals("free", service.state.value.searchSettings.defaultEngine)
            assertEquals("", search.readApiKey("keyed").assertSuccess())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun completedSaveRemainsAvailableUntilTheResumedHostConsumesIt() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val model = SearchEngineViewModel(search, "keyed", true)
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
            assertEquals(SearchEnginePhase.Editing, model.state.value.phase)
            model.consumeCompletion()
            assertEquals(SearchEnginePhase.Editing, model.state.value.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun savedListDoesNotLoadCatalogueAndReenteredCatalogueUsesCacheImmediately() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var loads = 0
        val cached = WebSearch(directory.root, service, dispatcher, { catalogue.associate { it.id to it.displayName } }) {
            loads++
            Result.Success(appJson.encodeToJsonElement(catalogue))
        }
        try {
            val list = SearchViewModel(cached, service)
            store.put("list", list)
            list.state.first { !it.busy }
            assertTrue(list.state.value.preferences.loaded)
            assertEquals(0, loads)
            val picker = SearchCatalogueViewModel(cached, service)
            store.put("picker", picker)
            picker.state.first { !it.busy }
            assertEquals(1, loads)
            store.clear()
            val reenteredList = SearchViewModel(cached, service)
            store.put("list-again", reenteredList)
            val reenteredPicker = SearchCatalogueViewModel(cached, service)
            store.put("picker-again", reenteredPicker)
            assertFalse(reenteredList.state.value.busy)
            assertFalse(reenteredPicker.state.value.busy)
            assertEquals(catalogue, reenteredPicker.state.value.preferences.catalogue)
            assertEquals(1, loads)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun failedMutationKeepsSavedSettingsAndCatalogueCached() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var loads = 0
        val cached = WebSearch(directory.root, service, dispatcher, { catalogue.associate { it.id to it.displayName } }) {
            loads++
            Result.Success(appJson.encodeToJsonElement(catalogue))
        }
        try {
            File(directory.root, "search.json").writeText("""{"engines":["free"],"apiKeys":{},"defaultEngine":"free"}""")
            cached.saveEngine("keyed", "", true).assertFailure()
            assertTrue(service.state.value.searchSettings.catalogueLoaded)
            assertTrue(service.state.value.searchSettings.loaded)
            val picker = SearchCatalogueViewModel(cached, service)
            store.put("picker", picker)
            picker.state.first { !it.busy }
            assertEquals(setOf("free"), picker.state.value.preferences.engines)
            assertEquals("free", picker.state.value.preferences.defaultEngine)
            assertEquals(1, loads)
        } finally { store.clear(); Dispatchers.resetMain() }
    }


}
