package com.zoffl.mybot.ui.settings

import io.mockk.every

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.mockk.mockk
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.encodeToJsonElement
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
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers { Result.Success(appJson.encodeToJsonElement(catalogue)) }
            }; request(firstArg<JsonObject>()) } }) }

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

    @Test fun backCanLeaveWhileTheCatalogueIsLoading() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        val requested = CompletableDeferred<Unit>()
        val response = CompletableDeferred<JsonElement>()
        val pending = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            requested.complete(Unit)
            Result.Success(response.await())
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            val model = fixtureSearchEngine(pending, "keyed", true)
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

    @Test fun savedListDoesNotLoadCatalogueAndReenteredCatalogueUsesCacheImmediately() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var loads = 0
        val cached = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            loads++
            Result.Success(appJson.encodeToJsonElement(catalogue))
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            val list = SearchViewModel(cached)
            store.put("list", list)
            list.state.first { it != Readiness.Loading }
            assertNotNull(assertIs<Readiness.Partial<SearchSetupState>>(list.state.value).state.settings)
            assertEquals(0, loads)
            val picker = SearchCatalogueViewModel(cached)
            store.put("picker", picker)
            picker.state.first { !it.busy }
            assertEquals(1, loads)
            store.clear()
            val reenteredList = SearchViewModel(cached)
            store.put("list-again", reenteredList)
            val reenteredPicker = SearchCatalogueViewModel(cached)
            store.put("picker-again", reenteredPicker)
            assertTrue(reenteredList.state.value is Readiness.Partial)
            assertFalse(reenteredPicker.state.value.busy)
            assertEquals(catalogue, assertNotNull(assertIs<Readiness.Partial<SearchSetupState>>(reenteredPicker.state.value.search).state.settings).catalogue)
            assertEquals(1, loads)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun failedMutationKeepsSavedSettingsAndCatalogueCached() = runTest(dispatcher) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var loads = 0
        val cached = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            loads++
            Result.Success(appJson.encodeToJsonElement(catalogue))
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            File(directory.root, "search.json").writeText("""{"engines":["free"],"apiKeys":{},"defaultEngine":"free"}""")
            cached.saveEngine("keyed", "", true).assertFailure()
            assertTrue(assertIs<Readiness.Ready<SearchPreferences>>(cached.state.value).state.settings.catalogueLoaded)
            assertIs<Readiness.Ready<SearchPreferences>>(cached.state.value)
            val picker = SearchCatalogueViewModel(cached)
            store.put("picker", picker)
            picker.state.first { !it.busy }
            assertEquals(setOf("free"), assertIs<Readiness.Ready<SearchPreferences>>(picker.state.value.search).state.settings.engines)
            assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(picker.state.value.search).state.defaultEngine)
            assertEquals(1, loads)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun catalogueFailureCanBeRetriedWithoutDiscardingTheEditorsIdentity() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        var attempts = 0
        val source = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            if (++attempts == 1) Result.Failure("Catalogue unavailable")
            else Result.Success(appJson.encodeToJsonElement(catalogue))
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            val model = fixtureSearchEngine(source, "optional", true)
            store.put("editor", model)
            model.state.first { !it.busy }
            assertEquals("Catalogue unavailable", model.state.value.message)
            model.save()
            assertEquals(SearchEnginePhase.Editing, model.state.value.phase)
            model.reload()
            model.state.first { !it.busy && it.message == null }
            assertEquals("optional", model.state.value.engine?.id)
            assertTrue(model.state.value.adding)
            assertNull(model.state.value.message)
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

    @Test fun editorRecoversAfterPreferencesBecomeReadable() = runTest(dispatcher) {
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
            model.reload()
            model.state.first { !it.busy && it.message == null }
            assertEquals("free", model.state.value.engine?.id)
            assertEquals("", model.state.value.apiKey)
            assertTrue(model.state.value.savedDefault)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun loadingBlocksEditsAndDeletionButDoesNotRetainAHiddenKey() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val source = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers { awaitCancellation() }
            }; request(firstArg<JsonObject>()) } })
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
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun cataloguePickerRetriesItsFailureAndRetainsTheSearchQuery() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        var attempts = 0
        val source = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            if (++attempts == 1) throw IllegalStateException("transport unavailable")
            Result.Success(appJson.encodeToJsonElement(catalogue))
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            val model = SearchCatalogueViewModel(source)
            store.put("picker", model)
            model.state.first { !it.busy }
            assertEquals("Could not load search engines.", model.state.value.message)
            model.editQuery("optional")
            model.reload()
            model.state.first { !it.busy && it.message == null }
            assertEquals("optional", model.state.value.query)
            assertNull(model.state.value.message)
            assertEquals(catalogue, assertIs<Readiness.Partial<SearchSetupState>>(model.state.value.search).state.settings?.catalogue)
        } finally { store.clear(); Dispatchers.resetMain() }
    }


}
