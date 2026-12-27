package com.zoffl.android.bot

import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every


import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.SearchSettings
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueScreen
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueUiState
import com.zoffl.android.bot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class SearchCatalogueScreenTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)
    @get:Rule val directory = TemporaryFolder()
    private val store = ViewModelStore()
    private val catalogue = listOf(
        SearchEngine("saved", "Saved engine", false, false),
        SearchEngine("meta-key", "Private catalogue", true, true),
        SearchEngine("optional", "Optional engine", true, false),
        SearchEngine("free", "Free engine", false, false),
    )

    @After fun close() { compose.runOnUiThread { store.clear() } }

    @Test fun availableEnginesCanBeFoundByNameOrIdAndSelectedForAdding() {
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(catalogue), mockDispatchers())
        runBlocking { search.saveEngine("saved", "", true).assertSuccess() }
        val model = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
        store.put("catalogue", model)
        val selected = mutableListOf<SettingsDestination.SearchEditor>()
        compose.setContent { MaterialTheme { SearchCatalogueScreen({ selected.add(it) }, model) } }
        compose.waitUntil { model.state.value !is SearchCatalogueUiState.Loading }
        compose.onNodeWithText("Saved engine").assertDoesNotExist()
        compose.onNodeWithText("Private catalogue").assertIsDisplayed()
        compose.onNodeWithText("API key required").assertIsDisplayed()
        compose.onNodeWithText("API key optional").assertIsDisplayed()
        compose.onNodeWithText("No API key needed").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("PRIVATE")
        compose.onNodeWithText("Private catalogue").assertIsDisplayed()
        compose.onNodeWithText("Optional engine").assertDoesNotExist()
        compose.onNodeWithText("Free engine").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("meta-key")
        compose.onNodeWithText("Private catalogue").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(SettingsDestination.SearchEditor("meta-key", adding = true)), selected) }
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("no-engine-matches")
        compose.onNodeWithText("Private catalogue").assertDoesNotExist()
        compose.onNodeWithText("No matching engines").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("")
        compose.onNodeWithText("Optional engine").assertIsDisplayed()
        compose.onNodeWithText("Saved engine").assertDoesNotExist()
        compose.onNodeWithText("No matching engines").assertDoesNotExist()
    }

    @Test fun unreadableSettingsKeepTheirErrorWhenTheUserFilters() {
        val settings = File(directory.root, "search.json").apply { writeText("invalid JSON") }
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(catalogue), mockDispatchers())
        val model = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
        store.put("catalogue", model)
        compose.setContent { MaterialTheme { SearchCatalogueScreen({}, model) } }
        compose.waitUntil { model.state.value !is SearchCatalogueUiState.Loading }
        compose.onNodeWithText("Could not load search engines.").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("No matching engines").assertDoesNotExist()
        settings.writeText("{}")
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("Optional")
        compose.onNodeWithText("Could not load search engines.").assertIsDisplayed()
        compose.onNodeWithText("Optional").assertIsDisplayed()
    }

    @Test fun initialLoadKeepsSearchAndPublishedEnginesVisible() {
        val source = MutableStateFlow<SearchState>(Readiness.Loading)
        val loadingSettings = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val search = mockk<StoredWebSearch> {
            every { state } returns source
            coEvery { load() } coAnswers {
                loadingSettings.complete(Unit)
                finish.await()
                Result.Success(Unit)
            }
        }
        val model = SearchCatalogueViewModel(search, fixtureSearchCatalogue(catalogue))
        store.put("catalogue", model)
        compose.setContent { MaterialTheme { SearchCatalogueScreen({}, model) } }

        compose.waitUntil { model.state.value is SearchCatalogueUiState.Loading && loadingSettings.isCompleted }
        val field = compose.onNodeWithContentDescription("Search engines").assertIsDisplayed()
        val progress = compose.onNodeWithTag("content-reload-progress").assertIsDisplayed()
        assertTrue(progress.fetchSemanticsNode().boundsInRoot.bottom <= field.fetchSemanticsNode().boundsInRoot.top)
        compose.runOnIdle {
            source.value = Readiness.Partial(SearchSetupState.NeedsDefault(SearchSettings()))
        }
        compose.onNodeWithText("Optional engine").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        field.performTextReplacement("Optional")
        compose.onNodeWithText("Optional engine").assertIsDisplayed()
        compose.onNodeWithText("Free engine").assertDoesNotExist()

        finish.complete(Unit)
        compose.waitUntil { model.state.value !is SearchCatalogueUiState.Loading }
        compose.onNodeWithTag("content-reload-progress").assertDoesNotExist()
        compose.onNodeWithText("Optional engine").assertIsDisplayed()
    }
}
