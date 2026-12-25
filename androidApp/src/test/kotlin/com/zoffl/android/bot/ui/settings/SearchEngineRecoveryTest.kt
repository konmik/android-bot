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
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.ui.settings.searchengine.DefaultEngineState
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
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
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class SearchEngineRecoveryTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val engines = listOf(SearchEngine("free", "Free", false, false), SearchEngine("keyed", "Keyed", true, true))

    private fun mockApp() = mockk<Application> {
        every { noBackupFilesDir } returns directory.root
        every { getString(R.string.search_settings_error_load) } returns "Could not load search settings."
        every { getString(R.string.search_settings_error_save) } returns "Could not save search engine settings."
    }

    @Test fun leavingTheEditorCancelsItsSettingsLoad() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val loading = MutableStateFlow<SearchState>(Readiness.Loading)
        val search = mockk<StoredWebSearch> {
            every { state } returns loading
            coEvery { loadEngine(any()) } coAnswers {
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
            assertIs<SearchEngineUiState.Loading>(model.state.value)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun unreadableSettingsPreventDeletion() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val saved = File(directory.root, "search.json").apply { writeText("invalid JSON") }
        val search = StoredWebSearch(
            SearchSettingsStore(mockApp(), mockDispatchers(dispatcher)),
            fixtureSearchCatalogue(engines),
        mockDispatchers(),
        )
        try {
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { it !is SearchEngineUiState.Loading }

            model.delete().assertFailure()
            assertEquals(UiText.Literal("Could not load search settings."), assertIs<SearchEngineUiState.Failed>(model.state.value).error)
            assertEquals("invalid JSON", saved.readText())
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun clearingTheViewModelClearsProjectedSavedKeyWithoutChangingStoredCredentials() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(
            SearchSettingsStore(mockApp(), mockDispatchers(dispatcher)),
            fixtureSearchCatalogue(engines),
        mockDispatchers(),
        )
        try {
            search.saveEngine("keyed", "saved-key", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { it is SearchEngineUiState.Loaded }
            assertEquals("saved-key", assertIs<SearchEngineUiState.Loaded>(model.state.value).savedKey)

            store.clear()
            runCurrent()

            assertEquals("", assertIs<SearchEngineUiState.Loaded>(model.state.value).savedKey)
            assertEquals("saved-key", search.loadEngine("keyed").assertSuccess().apiKey)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test fun unavailableSettingsKeepTheLoadedEngineMetadata() = runTest(dispatcher) {
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val search = StoredWebSearch(
            SearchSettingsStore(mockApp(), mockDispatchers(dispatcher)),
            fixtureSearchCatalogue(engines),
        mockDispatchers(),
        )
        try {
            search.saveEngine("keyed", "saved-key", true).assertSuccess()
            val model = fixtureSearchEngine(search, "keyed", false)
            store.put("editor", model)
            model.state.first { it is SearchEngineUiState.Loaded }

            File(directory.root, "search.json").writeText("invalid JSON")
            search.readDefaultEngine().assertFailure()
            val unavailable = assertIs<SearchEngineUiState.Loaded>(
                model.state.first { it is SearchEngineUiState.Loaded && it.defaultState == DefaultEngineState.Unavailable }
            )

            assertEquals("Keyed", unavailable.engine.displayName)
            assertEquals("saved-key", unavailable.savedKey)
            assertEquals("keyed", unavailable.engine.id)
        } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
