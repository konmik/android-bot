package com.zoffl.mybot.ui.settings

import io.mockk.every


import com.zoffl.mybot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.mockk
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.search.StoredWebSearch
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import java.io.File
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.busy
import com.zoffl.mybot.ui.settings.searchengine.saving
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchEngineRecoveryTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val engines = listOf(SearchEngine("free", "Free", false, false), SearchEngine("keyed", "Keyed", true, true))

    @Test fun leavingTheEditorCancelsItsSettingsLoad() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val loading = MutableStateFlow<SearchState>(Readiness.Loading)
        val search = mockk<StoredWebSearch> {
            every { state } returns loading
            coEvery { load() } coAnswers {
                entered.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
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

    @Test fun unreadableSettingsPreventDeletion() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val saved = File(directory.root, "search.json").apply { writeText("invalid JSON") }
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
            fixtureSearchCatalogue(engines))
        try {
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }

            model.requestDelete()
            model.delete()
            runCurrent()

            assertNull(model.state.value.engine)
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
            assertEquals("Could not load search settings.", model.state.value.message)
            assertEquals("invalid JSON", saved.readText())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun liveClearAndDiscardReleaseProjectedKeysWithoutChangingStoredCredentials() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
            fixtureSearchCatalogue(engines))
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
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
            fixtureSearchCatalogue(engines))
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
            search.readDefaultEngine().assertFailure()
            val unavailable = model.state.first { it.engineIds.isEmpty() && it.defaultEngine == null }

            assertEquals(SearchEngineDialog.Delete("Keyed"), unavailable.dialog)
            assertEquals("Keyed", unavailable.engine?.displayName)
            assertEquals("unsaved-key", unavailable.apiKey)
            assertEquals("saved-key", unavailable.savedKey)
            assertEquals("keyed", unavailable.engine?.id)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun savingKeepsTheSubmittedKeyAndBlocksCompetingEditorActions() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
            fixtureSearchCatalogue(engines))
        try {
            search.saveEngine("free", "", true).assertSuccess()
            search.saveEngine("keyed", "original-key", false).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }
            model.editKey("submitted-key")
            model.requestDelete()
            model.save()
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
