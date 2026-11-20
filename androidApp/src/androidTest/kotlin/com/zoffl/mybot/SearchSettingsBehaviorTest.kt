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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.search.SearchScreen
import com.zoffl.mybot.ui.settings.search.SearchViewModel
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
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

    @Test
    fun savedEnginesExplainTheirCurrentKeyRequirementsAndOpenTheirOwnEditor() {
        val original = listOf(
            SearchEngine("default", "Default engine", true, false, false),
            SearchEngine("keyed", "Saved key engine", true, true, true),
            SearchEngine("changed", "New key requirement", true, false, false),
            SearchEngine("optional", "Optional key engine", true, true, false),
            SearchEngine("removed", "Removed engine", true, false, false),
            SearchEngine("free", "Free engine", true, false, false),
        )
        val names = original.associate { it.id to it.displayName }
        val initial = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { names }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(original))
        }
            }; request(firstArg<JsonObject>()) } })
        runBlocking {
            for (engine in original) {
                initial.saveEngine(engine.id, if (engine.id == "keyed") "private-api-key" else "",
                    useAsDefault = engine.id == "default").assertSuccess()
            }
        }
        val current = original.filterNot { it.id == "removed" }.map {
            if (it.id == "changed") it.copy(hasApiKey = true, requiresKey = true) else it
        }
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { names }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(current))
        }
            }; request(firstArg<JsonObject>()) } })
        runBlocking { search.loadCatalogue().assertSuccess() }
        val edits = mutableListOf<SettingsDestination.SearchEditor>()
        val model = SearchViewModel(search).also { models.put("search", it) }
        compose.setContent {
            MaterialTheme { SearchScreen(onAdd = {}, onEdit = { edits += it }, model = model) }
        }

        for (summary in listOf("Default search engine", "API key saved", "API key required",
            "API key optional", "Saved engine", "No API key needed")) {
            compose.onNodeWithText(summary).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("private-api-key").assertDoesNotExist()
        for (engine in original) {
            compose.onNodeWithText(engine.displayName).performScrollTo().performClick()
        }
        compose.runOnIdle {
            assertEquals(original.map { SettingsDestination.SearchEditor(it.id, adding = false) }, edits)
        }
    }

    @Test
    fun failedSearchSettingsLoadAgainWhenReopened() {
        val available = AtomicBoolean(false)
        val reads = AtomicInteger()
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers {
            reads.incrementAndGet()
            if (!available.get()) throw IOException("Names unavailable")
            emptyMap()
        }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers { Result.Success(appJson.encodeToJsonElement(emptyList<SearchEngine>())) }
            }; request(firstArg<JsonObject>()) } })
        val model = mutableStateOf(SearchViewModel(search).also { models.put("search", it) })
        compose.setContent {
            MaterialTheme { SearchScreen(onAdd = {}, onEdit = {}, model = model.value) }
        }

        compose.waitUntil {
            val state = search.state.value
            state is Readiness.Partial && state.state.error != null
        }
        compose.onNodeWithText("Could not load search settings.").assertIsDisplayed()
        compose.onNodeWithText("Add search engine").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        assertEquals(1, reads.get())
        compose.runOnIdle {
            available.set(true)
            model.value = SearchViewModel(search).also { models.put("search", it) }
        }
        compose.waitUntil {
            val state = search.state.value
            state is Readiness.Partial && state.state.settings != null && state.state.error == null
        }
        compose.onNodeWithText("No engines added yet").assertIsDisplayed()
        compose.onNodeWithText("Add search engine").assertIsDisplayed()
        compose.onNodeWithText("Could not load search settings.").assertDoesNotExist()
        assertEquals(2, reads.get())
    }
}
