package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every


import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.mockk
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.search.SearchScreen
import com.zoffl.android.bot.ui.settings.search.SearchViewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchSettingsBehaviorTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()
    private val models = ViewModelStore()

    @After
    fun closeModels() {
        compose.runOnIdle { models.clear() }
    }

    private fun mockApp(): Application = mockk {
        every { noBackupFilesDir } returns directory.root
        every { getString(any()) } answers { InstrumentationRegistry.getInstrumentation().targetContext.getString(firstArg()) }
    }

    @Test
    fun savedEnginesExplainTheirCurrentKeyRequirementsAndOpenTheirOwnEditor() {
        val original = listOf(
            SearchEngine("default", "Default engine", false, false),
            SearchEngine("keyed", "Saved key engine", true, true),
            SearchEngine("changed", "New key requirement", false, false),
            SearchEngine("optional", "Optional key engine", true, false),
            SearchEngine("removed", "Removed engine", false, false),
            SearchEngine("free", "Free engine", false, false),
        )
        val initial = StoredWebSearch(SearchSettingsStore(mockApp(), mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(original), mockDispatchers())
        runBlocking {
            for (engine in original) {
                initial.saveEngine(engine.id, if (engine.id == "keyed") "private-api-key" else "",
                    useAsDefault = engine.id == "default").assertSuccess()
            }
        }
        val current = original.filterNot { it.id == "removed" }.map {
            if (it.id == "changed") it.copy(hasApiKey = true, requiresKey = true) else it
        }
        val search = StoredWebSearch(SearchSettingsStore(mockApp(), mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(current), mockDispatchers())
        runBlocking { search.load().assertSuccess() }
        val edits = mutableListOf<SettingsDestination.SearchEditor>()
        val model = SearchViewModel(search).also { models.put("search", it) }
        compose.setContent {
            MaterialTheme { SearchScreen(onAdd = {}, onEdit = { edits += it }, model = model) }
        }

        for (summary in listOf("Default search engine", "API key saved", "API key required",
            "API key optional", "No API key needed")) {
            compose.onNodeWithText(summary).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("private-api-key").assertDoesNotExist()
        compose.onNodeWithText("Removed engine").assertDoesNotExist()
        for (engine in current) {
            compose.onNodeWithText(engine.displayName).performScrollTo().performClick()
        }
        compose.runOnIdle {
            assertEquals(current.map { SettingsDestination.SearchEditor(it.id, adding = false) }, edits)
        }
    }

    @Test
    fun failedSearchSettingsLoadAgainWhenReopened() {
        val settings = File(directory.root, "search.json").apply { writeText("invalid JSON") }
        val search = StoredWebSearch(SearchSettingsStore(mockApp(), mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(emptyList()), mockDispatchers())
        val model = mutableStateOf(SearchViewModel(search).also { models.put("search", it) })
        compose.setContent {
            MaterialTheme { SearchScreen(onAdd = {}, onEdit = {}, model = model.value) }
        }

        compose.waitUntil {
            val state = search.state.value
            state is Readiness.Partial && state.state is SearchSetupState.Failed
        }
        compose.onNodeWithText("Could not load search settings.").assertIsDisplayed()
        compose.onNodeWithText("Add search engine").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.runOnIdle {
            settings.writeText("{}")
            model.value = SearchViewModel(search).also { models.put("search", it) }
        }
        compose.waitUntil {
            val state = search.state.value
            state is Readiness.Partial && state.state is SearchSetupState.NeedsDefault
        }
        compose.onNodeWithText("No engines added yet").assertIsDisplayed()
        compose.onNodeWithText("Add search engine").assertIsDisplayed()
        compose.onNodeWithText("Could not load search settings.").assertDoesNotExist()
    }
}
