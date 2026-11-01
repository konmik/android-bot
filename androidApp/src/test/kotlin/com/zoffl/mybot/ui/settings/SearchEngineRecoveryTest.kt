package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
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
                val search = WebSearch(directory.newFolder(), dispatcher, { emptyMap() }) {
                    if (failing) throw failure
                    Result.Success(appJson.encodeToJsonElement(engines))
                }
                try {
                    val model = SearchEngineViewModel(search, "keyed", true)
                    store.put("editor", model)
                    model.state.first { !it.busy }
                    assertEquals(expected, model.state.value.message)
                    assertNull(model.state.value.engine)
                    failing = false
                    model.reload()
                    model.state.first { !it.busy }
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
        val search = WebSearch(directory.root, dispatcher, { emptyMap() }) {
            entered.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        try {
            val model = SearchEngineViewModel(search, "keyed", true)
            store.put("editor", model)
            entered.await()
            assertFalse(cancelled.isCompleted)
            store.clear()
            cancelled.await()
            assertNull(model.state.value.message)
            assertEquals("", model.state.value.apiKey)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test fun savingKeepsTheSubmittedKeyAndBlocksCompetingEditorActions() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = WebSearch(directory.root, dispatcher, { emptyMap() }) {
            Result.Success(appJson.encodeToJsonElement(engines))
        }
        try {
            search.saveEngine("free", "", true).assertSuccess()
            search.saveEngine("keyed", "original-key", false).assertSuccess()
            val model = SearchEngineViewModel(search, "keyed", false)
            store.put("editor", model)
            model.state.first { !it.busy }
            model.editKey("submitted-key")
            model.requestDelete()
            model.save()
            assertTrue(model.state.value.saving)
            model.reload()
            model.editKey("replacement-key")
            model.selectDefault(true)
            model.dismissDialog()
            model.requestDelete()
            model.delete()
            assertEquals("submitted-key", model.state.value.apiKey)
            assertFalse(model.state.value.useAsDefault)
            assertEquals(SearchEngineDialog.Delete, model.state.value.dialog)
            assertEquals(SearchEnginePhase.Saving, model.state.value.phase)
            runCurrent()
            assertEquals(SearchEnginePhase.Completed, model.state.value.phase)
            assertEquals("submitted-key", search.readApiKey("keyed").assertSuccess())
            assertEquals(SearchEngineDialog.None, model.state.value.dialog)
        } finally { store.clear(); Dispatchers.resetMain() }
    }
}
