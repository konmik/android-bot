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
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import java.io.File
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchEngineRecoveryTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val engines = listOf(SearchEngine("free", "Free", true, false, false), SearchEngine("keyed", "Keyed", false, true, true))

    @Test fun catalogueExceptionsBecomeRecoverableEditorErrors() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        try {
            for ((failure, expected) in listOf(
                IllegalArgumentException("Catalogue rejected") to "Catalogue rejected",
                IllegalArgumentException() to "Could not load search engine settings.",
                IllegalStateException("Private transport detail") to "Could not load search engine settings.",
            )) {
                val store = ViewModelStore()
                var failing = true
                val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.newFolder() }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
                    if (failing) throw failure
                    Result.Success(appJson.encodeToJsonElement(engines))
                }
            }; request(firstArg<JsonObject>()) } })
                try {
                    val model = fixtureSearchEngine(search, "keyed", true)
                    store.put("editor", model)
                    model.state.first { !it.busy }
                    assertEquals(expected, model.state.value.message)
                    assertNull(model.state.value.engine)
                    failing = false
                    model.reload()
                    model.state.first { !it.busy && it.message == null }
                    assertEquals("keyed", model.state.value.engine?.id)
                    assertNull(model.state.value.message)
                } finally { store.clear() }
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun leavingTheEditorCancelsItsCatalogueRequest() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            entered.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            val model = fixtureSearchEngine(search, "keyed", true)
            store.put("editor", model)
            entered.await()
            assertFalse(cancelled.isCompleted)
            store.clear()
            cancelled.await()
            assertNull(model.state.value.message)
            assertEquals("", model.state.value.apiKey)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun unavailableInitialEngineCannotOpenDeleteOrChangeStoredSettings() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers { Result.Failure("Catalogue unavailable") }
            }; request(firstArg<JsonObject>()) } })
        try {
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }

            model.requestDelete()
            model.delete()
            runCurrent()

            assertNull(model.state.value.engine)
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
            assertEquals("Catalogue unavailable", model.state.value.message)
            assertFalse(File(directory.root, "search.json").exists())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun liveClearAndDiscardReleaseProjectedKeysWithoutChangingStoredCredentials() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { engines.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(engines))
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            search.saveEngine("keyed", "saved-key", true).assertSuccess()
            for (discard in listOf(false, true)) {
                val model = fixtureSearchEngine(search, "keyed", false)
                store.put("editor", model)
                model.state.first { !it.busy }
                model.editKey("unsaved-key")
                model.revealKey()
                model.requestBack { error("An edited key requires confirmation") }
                runCurrent()
                assertEquals("unsaved-key", model.state.value.apiKey)
                assertEquals("saved-key", model.state.value.savedKey)
                assertTrue(model.state.value.keyVisible)
                assertEquals(SearchEngineDialog.Discard, model.state.value.dialog)
                var back = 0

                if (discard) model.discard { back++ } else model.clear()
                runCurrent()

                assertEquals("", model.state.value.apiKey)
                assertEquals("", model.state.value.savedKey)
                assertFalse(model.state.value.keyVisible)
                assertEquals(SearchEngineDialog.None, model.state.value.dialog)
                assertEquals(if (discard) 1 else 0, back)
                assertEquals("saved-key", search.readApiKey("keyed").assertSuccess())
            }
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun unavailableSettingsKeepTheDeleteDialogNameAndOpenDraft() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { engines.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(engines))
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            search.saveEngine("keyed", "saved-key", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }
            model.editKey("unsaved-key")
            model.requestDelete()
            runCurrent()
            assertEquals(SearchEngineDialog.Delete("Keyed"), model.state.value.dialog)

            File(directory.root, "search.json").writeText("invalid JSON")
            search.search(buildJsonObject { put("query", "test") }).assertFailure()
            val unavailable = model.state.first { it.engineIds.isEmpty() && it.defaultEngine == null }

            assertEquals(SearchEngineDialog.Delete("Keyed"), unavailable.dialog)
            assertTrue(unavailable.engineNames.isEmpty())
            assertEquals("Keyed", unavailable.engine?.displayName)
            assertEquals("unsaved-key", unavailable.apiKey)
            assertEquals("saved-key", unavailable.savedKey)
            assertEquals("keyed", unavailable.engine?.id)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun savingKeepsTheSubmittedKeyAndBlocksCompetingEditorActions() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(engines))
        }
            }; request(firstArg<JsonObject>()) } })
        try {
            search.saveEngine("free", "", true).assertSuccess()
            search.saveEngine("keyed", "original-key", false).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }
            model.editKey("submitted-key")
            model.requestDelete()
            model.save()
            model.reload()
            model.editKey("replacement-key")
            model.selectDefault(true)
            model.dismissDialog()
            model.requestDelete()
            model.delete()
            val saving = model.state.first { it.phase == SearchEnginePhase.Saving }
            assertTrue(saving.saving)
            assertEquals("submitted-key", saving.apiKey)
            assertFalse(saving.useAsDefault)
            assertEquals(SearchEngineDialog.Delete("Keyed"), saving.dialog)
            runCurrent()
            assertEquals(SearchEnginePhase.Completed, model.state.value.phase)
            assertEquals("submitted-key", search.readApiKey("keyed").assertSuccess())
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
}
