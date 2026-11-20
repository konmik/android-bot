package com.zoffl.mybot

import io.mockk.every

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.mybot.stateful.search.StoredWebSearch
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
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueScreen
import com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchCatalogueScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()
    private val store = ViewModelStore()
    private val catalogue = listOf(
        SearchEngine("saved", "Saved engine", true, false, false),
        SearchEngine("meta-key", "Private catalogue", false, true, true),
        SearchEngine("optional", "Optional engine", true, true, false),
        SearchEngine("free", "Free engine", true, false, false),
    )

    @After fun close() { compose.runOnUiThread { store.clear() } }

    @Test fun availableEnginesCanBeFoundByNameOrIdAndSelectedForAdding() {
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(catalogue))
        }
            }; request(firstArg<JsonObject>()) } })
        runBlocking { search.saveEngine("saved", "", true).assertSuccess() }
        val model = SearchCatalogueViewModel(search)
        store.put("catalogue", model)
        val selected = mutableListOf<SettingsDestination.SearchEditor>()
        compose.setContent { MaterialTheme { SearchCatalogueScreen({ selected.add(it) }, model) } }
        compose.waitUntil { !model.state.value.busy }
        compose.onNodeWithText("Saved engine").assertDoesNotExist()
        compose.onNodeWithText("Private catalogue").assertIsDisplayed()
        compose.onNodeWithText("API key required").assertIsDisplayed()
        compose.onNodeWithText("API key optional").assertIsDisplayed()
        compose.onNodeWithText("No API key needed").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("PRIVATE")
        closeSoftKeyboard()
        compose.onNodeWithText("Private catalogue").assertIsDisplayed()
        compose.onNodeWithText("Optional engine").assertDoesNotExist()
        compose.onNodeWithText("Free engine").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("meta-key")
        closeSoftKeyboard()
        compose.onNodeWithText("Private catalogue").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(SettingsDestination.SearchEditor("meta-key", adding = true)), selected) }
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("no-engine-matches")
        closeSoftKeyboard()
        compose.onNodeWithText("Private catalogue").assertDoesNotExist()
        compose.onNodeWithText("No matching engines").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("")
        closeSoftKeyboard()
        compose.onNodeWithText("Optional engine").assertIsDisplayed()
        compose.onNodeWithText("Saved engine").assertDoesNotExist()
        compose.onNodeWithText("No matching engines").assertDoesNotExist()
    }

    @Test fun aFailedCatalogueCanBeRetriedWithoutDiscardingTheQuery() {
        var failRequest = true
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            if (failRequest) Result.Failure("The catalogue is unavailable")
            else Result.Success(appJson.encodeToJsonElement(catalogue))
        }
            }; request(firstArg<JsonObject>()) } })
        runBlocking { search.load().assertSuccess() }
        val model = SearchCatalogueViewModel(search)
        store.put("catalogue", model)
        compose.setContent { MaterialTheme { SearchCatalogueScreen({}, model) } }
        compose.waitUntil { !model.state.value.busy }
        compose.onNodeWithText("Could not load search engines.").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithText("No matching engines").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search engines").performTextReplacement("Optional")
        closeSoftKeyboard()
        compose.runOnIdle { failRequest = false }
        compose.onNodeWithText("Retry").performClick()
        compose.waitUntil { !model.state.value.busy }
        compose.onNodeWithText("Optional engine").assertIsDisplayed()
        compose.onNodeWithText("Free engine").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Could not load search engines.").assertDoesNotExist()
        compose.runOnIdle { assertEquals("Optional", model.state.value.query) }
    }

    @Test fun reloadingKeepsExistingEnginesAndSearchVisible() {
        val source = MutableStateFlow<SearchState>(Readiness.Partial(SearchSetupState(
            SearchSettings(catalogue = catalogue, catalogueLoaded = true),
        )))
        val finish = CompletableDeferred<Unit>()
        val search = mockk<StoredWebSearch> {
            every { state } returns source
            coEvery { loadCatalogue() } coAnswers { finish.await(); Result.Success(Unit) }
        }
        val model = SearchCatalogueViewModel(search)
        store.put("catalogue", model)
        compose.setContent { MaterialTheme { SearchCatalogueScreen({}, model) } }
        compose.onNodeWithText("Optional engine").assertIsDisplayed()

        compose.runOnIdle { model.reload() }
        compose.waitUntil { model.state.value.busy }
        val field = compose.onNodeWithContentDescription("Search engines").assertIsDisplayed()
        val progress = compose.onNodeWithTag("content-reload-progress").assertIsDisplayed()
        assertTrue(field.fetchSemanticsNode().boundsInRoot.bottom <= progress.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Optional engine").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        field.performTextReplacement("Optional")
        closeSoftKeyboard()
        compose.onNodeWithText("Optional engine").assertIsDisplayed()
        compose.onNodeWithText("Free engine").assertDoesNotExist()

        finish.complete(Unit)
        compose.waitUntil { !model.state.value.busy }
        compose.onNodeWithTag("content-reload-progress").assertDoesNotExist()
        compose.onNodeWithText("Optional engine").assertIsDisplayed()
    }
}
