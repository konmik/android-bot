package com.zoffl.mybot

import io.mockk.every

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.util.assertSuccess

import kotlin.IgnorableReturnValue
import com.zoffl.mybot.util.Result

import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineScreen
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchEngineScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()
    private val store = ViewModelStore()
    private val restoration by lazy { StateRestorationTester(compose) }
    private val destination = SettingsDestination.SearchEditor("keyed engine", false)
    private val catalogue = listOf(SearchEngine("free engine", "Free Engine", true, false, false), SearchEngine("keyed engine", "Keyed Engine", false, true, true))
    private val search by lazy { StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers { Result.Success(appJson.encodeToJsonElement(catalogue)) }
            }; request(firstArg<JsonObject>()) } }) }
    private val saved = AtomicInteger()
    private val backed = AtomicInteger()

    @IgnorableReturnValue
    private fun openEditor(): SearchEngineViewModel {
        runBlocking {
            search.saveEngine("free engine", "", true).assertSuccess()
            search.saveEngine("keyed engine", "saved-key", false).assertSuccess()
        }
        val model = fixtureSearchEngine(search, destination.engineId, destination.adding)
        store.put("editor", model)
        restoration.setContent {
            MaterialTheme {
                BackHandler { backed.incrementAndGet() }
                SearchEngineScreen(destination, { backed.incrementAndGet() }, { saved.incrementAndGet() },
                    model = model)
            }
        }
        compose.waitUntil { !model.state.value.busy }
        return model
    }

    @After fun close() { store.clear() }

    @Test fun theFirstEngineCanBeSavedWithoutAnOptionalApiKey() {
        val engine = SearchEngine("optional", "Optional Engine", false, true, false)
        val settings = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { mapOf(engine.id to engine.displayName) }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(listOf(engine)))
        }
            }; request(firstArg<JsonObject>()) } })
        val launch = SettingsDestination.SearchEditor(engine.id, true)
        val model = fixtureSearchEngine(settings, engine.id, true)
        store.put("optional-editor", model)
        compose.setContent {
            MaterialTheme { SearchEngineScreen(launch, {}, { saved.incrementAndGet() }, model = model) }
        }
        compose.waitUntil { !model.state.value.busy }
        compose.onNodeWithText("Optional").assertIsDisplayed()
        compose.onNodeWithText("Your first engine will be selected as the default.").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("", runBlocking { settings.readApiKey(engine.id).assertSuccess() })
        when (val source = settings.state.value) {
            is Readiness.Ready -> assertEquals(engine.id, source.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("The first saved engine must become ready.")
        }
    }

    @Test fun deletingTheOnlyEngineWarnsThatSearchWillNeedSetupAgain() {
        val engine = SearchEngine("only", "Only Engine", false, false, false)
        val settings = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { mapOf(engine.id to engine.displayName) }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(listOf(engine)))
        }
            }; request(firstArg<JsonObject>()) } })
        runBlocking { settings.saveEngine(engine.id, "", true).assertSuccess() }
        val launch = SettingsDestination.SearchEditor(engine.id, false)
        val model = fixtureSearchEngine(settings, engine.id, false)
        store.put("only-editor", model)
        compose.setContent {
            MaterialTheme { SearchEngineScreen(launch, {}, { saved.incrementAndGet() }, model = model) }
        }
        compose.waitUntil { !model.state.value.busy }
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("This removes the engine and its saved API key. You will need to add an engine before searching again.").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Delete Only Engine?").assertDoesNotExist()
        compose.onNodeWithText("Only Engine").assertIsDisplayed()
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil { saved.get() == 1 }
        when (val source = settings.state.value) {
            is Readiness.Partial -> assertTrue(source.state.settings?.engines.isNullOrEmpty())
            is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> fail("Deleting the only engine must require search setup.")
        }
    }

    @Test fun deletingTheDefaultEngineNamesAndSelectsItsReplacement() {
        openEditor()
        runBlocking { search.saveEngine("keyed engine", "saved-key", true).assertSuccess() }
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("This removes the engine and its saved API key. Free Engine will become the default search engine.").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil { saved.get() == 1 }
        when (val source = search.state.value) {
            is Readiness.Ready -> assertEquals("free engine", source.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("The replacement default must keep search ready.")
        }
    }

    @Test fun editingSavedKeyAndDefaultSavesBothTogether() {
        openEditor()
        compose.onNodeWithText("API key").assertIsDisplayed().assertTextContains("saved-key")
        compose.onNodeWithText("API key").performTextReplacement("replacement-key")
        closeSoftKeyboard()
        compose.onNodeWithText("Select as default search engine").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("replacement-key", runBlocking { search.readApiKey("keyed engine").assertSuccess() })
        when (val source = search.state.value) {
            is Readiness.Ready -> assertEquals("keyed engine", source.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("Saved default must make search ready.")
        }
    }

    @Test fun toolbarAndSystemBackRequireDiscardBeforeLeavingEditedKey() {
        openEditor()
        compose.onNodeWithText("API key").performTextReplacement("discarded-key")
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("API key").assertTextContains("discarded-key")
        pressBack()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        assertEquals(0, backed.get())
        compose.onNodeWithText("Discard").performClick()
        compose.waitUntil { backed.get() == 1 }
        assertEquals("saved-key", runBlocking { search.readApiKey("keyed engine").assertSuccess() })
    }

    @Test fun deletingEngineRequiresSeparateConfirmationAndCancelPreservesKey() {
        openEditor()
        compose.onNodeWithText("Keyed Engine").assertIsDisplayed()
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete Keyed Engine?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertEquals("saved-key", runBlocking { search.readApiKey("keyed engine").assertSuccess() })
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("", runBlocking { search.readApiKey("keyed engine").assertSuccess() })
        when (val source = search.state.value) {
            is Readiness.Ready -> assertTrue("keyed engine" !in source.state.settings.engines)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("The remaining default must keep search ready.")
        }
    }
    @Test fun editorDraftSurvivesCompositionRecreation() {
        openEditor()
        compose.onNodeWithText("API key").performTextReplacement("draft-key")
        closeSoftKeyboard()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("API key").assertTextContains("draft-key")
        assertEquals("saved-key", runBlocking { search.readApiKey("keyed engine").assertSuccess() })
    }

    @Test fun completedSaveNavigatesOnlyFromTheResumedRestoredScreen() {
        runBlocking { search.saveEngine("keyed engine", "saved-key", true).assertSuccess() }
        val model = fixtureSearchEngine(search, destination.engineId, destination.adding)
        store.put("retained-editor", model)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        val oldSaved = AtomicInteger()
        var restored = false
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        restoration.setContent {
            val onSaved: () -> Unit = if (restored) ({ saved.incrementAndGet() }) else ({ oldSaved.incrementAndGet() })
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaterialTheme {
                    SearchEngineScreen(destination, {}, onSaved, model = model)
                }
            }
        }
        compose.waitUntil { !model.state.value.busy }
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.CREATED
            model.editKey("retained-key")
            model.save()
        }
        compose.waitUntil { model.state.value.phase == SearchEnginePhase.Completed }
        assertEquals(0, oldSaved.get())
        compose.runOnIdle { restored = true }
        restoration.emulateSavedInstanceStateRestore()
        assertEquals(0, saved.get())
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitUntil { saved.get() == 1 }
        assertEquals(0, oldSaved.get())
        assertEquals("retained-key", runBlocking { search.readApiKey("keyed engine").assertSuccess() })
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(1, saved.get()) }
    }

}
