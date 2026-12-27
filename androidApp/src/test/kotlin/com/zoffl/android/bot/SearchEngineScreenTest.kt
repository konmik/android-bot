package com.zoffl.android.bot

import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every


import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.mockk
import com.zoffl.android.bot.fixtures.fixtureSearchEngine
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.search.searchEngineIds
import kotlinx.coroutines.Dispatchers

import com.zoffl.android.bot.result.assertSuccess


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
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.pressBack as pressBackAction
import androidx.test.espresso.matcher.RootMatchers.isDialog as isDialogRoot
import androidx.test.espresso.matcher.ViewMatchers.isRoot
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.ui.settings.SettingsDestination
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineScreen
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineUiState
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class SearchEngineScreenTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)
    @get:Rule val directory = TemporaryFolder()
    private val store = ViewModelStore()
    private val restoration by lazy { StateRestorationTester(compose) }
    private val destination = SettingsDestination.SearchEditor("keyed engine", false)
    private val catalogue = listOf(SearchEngine("free engine", "Free Engine", false, false), SearchEngine("keyed engine", "Keyed Engine", true, true))
    private val search by lazy { StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(catalogue), mockDispatchers()) }
    private val saved = AtomicInteger()
    private val backed = AtomicInteger()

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
        compose.waitUntil { model.state.value !is SearchEngineUiState.Loading }
        return model
    }

    @After fun close() { store.clear() }

    @Test fun theFirstEngineCanBeSavedWithoutAnOptionalApiKey() {
        val engine = SearchEngine("optional", "Optional Engine", true, false)
        val settings = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(listOf(engine)), mockDispatchers())
        val launch = SettingsDestination.SearchEditor(engine.id, true)
        val model = fixtureSearchEngine(settings, engine.id, true)
        store.put("optional-editor", model)
        compose.setContent {
            MaterialTheme { SearchEngineScreen(launch, {}, { saved.incrementAndGet() }, model = model) }
        }
        compose.waitUntil { model.state.value !is SearchEngineUiState.Loading }
        compose.onNodeWithText("Optional").assertIsDisplayed()
        compose.onNodeWithText("Your first engine will be selected as the default.").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("", runBlocking { settings.loadEngine(engine.id).assertSuccess().apiKey })
        when (val source = settings.state.value) {
            is Readiness.Ready -> assertEquals(engine.id, source.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("The first saved engine must become ready.")
        }
    }

    @Test fun deletingTheOnlyEngineWarnsThatSearchWillNeedSetupAgain() {
        val engine = SearchEngine("only", "Only Engine", false, false)
        val settings = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(Dispatchers.IO)),
            fixtureSearchCatalogue(listOf(engine)), mockDispatchers())
        runBlocking { settings.saveEngine(engine.id, "", true).assertSuccess() }
        val launch = SettingsDestination.SearchEditor(engine.id, false)
        val model = fixtureSearchEngine(settings, engine.id, false)
        store.put("only-editor", model)
        compose.setContent {
            MaterialTheme { SearchEngineScreen(launch, {}, { saved.incrementAndGet() }, model = model) }
        }
        compose.waitUntil { model.state.value !is SearchEngineUiState.Loading }
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("This removes the engine. You will need to add an engine before searching again.").assertIsDisplayed()
        onView(isRoot()).inRoot(isDialogRoot()).perform(pressBackAction())
        compose.onNodeWithText("Delete Only Engine?").assertDoesNotExist()
        compose.onNodeWithText("Only Engine").assertIsDisplayed()
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil { saved.get() == 1 }
        when (val source = settings.state.value) {
            is Readiness.Partial -> assertTrue((source.state as? SearchSetupState.NeedsDefault)?.settings?.let(::searchEngineIds).isNullOrEmpty())
            is Readiness.Ready, Readiness.Loading, Readiness.NotSetUp -> fail("Deleting the only engine must require search setup.")
        }
    }

    @Test fun deletingTheDefaultEngineNamesAndSelectsItsReplacement() {
        openEditor()
        runBlocking { search.saveEngine("keyed engine", "saved-key", true).assertSuccess() }
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("This removes the engine and its saved API key. Free Engine will become the default search engine.").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5_000) { saved.get() == 1 }
        when (val source = search.state.value) {
            is Readiness.Ready -> assertEquals("free engine", source.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("The replacement default must keep search ready.")
        }
    }

    @Test fun editingSavedKeyAndDefaultSavesBothTogether() {
        openEditor()
        compose.onNodeWithText("API key").assertIsDisplayed().assertTextContains("saved-key")
        compose.onNodeWithText("API key").performTextReplacement("replacement-key")
        compose.onNodeWithText("Select as default search engine").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("replacement-key", runBlocking { search.loadEngine("keyed engine").assertSuccess().apiKey })
        when (val source = search.state.value) {
            is Readiness.Ready -> assertEquals("keyed engine", source.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("Saved default must make search ready.")
        }
    }

    @Test fun toolbarAndSystemBackRequireDiscardBeforeLeavingEditedKey() {
        openEditor()
        compose.onNodeWithText("API key").performTextReplacement("discarded-key")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("API key").assertTextContains("discarded-key")
        pressBack()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        assertEquals(0, backed.get())
        compose.onNodeWithText("Discard").performClick()
        compose.waitUntil { backed.get() == 1 }
        assertEquals("saved-key", runBlocking { search.loadEngine("keyed engine").assertSuccess().apiKey })
    }

    @Test fun deletingEngineRequiresSeparateConfirmationAndCancelPreservesKey() {
        openEditor()
        compose.onNodeWithText("Keyed Engine").assertIsDisplayed()
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete Keyed Engine?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertEquals("saved-key", runBlocking { search.loadEngine("keyed engine").assertSuccess().apiKey })
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("", runBlocking { search.loadEngine("keyed engine").assertSuccess().apiKey })
        when (val source = search.state.value) {
            is Readiness.Ready -> assertTrue("keyed engine" !in searchEngineIds(source.state.settings))
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("The remaining default must keep search ready.")
        }
    }
    @Test fun editorDraftSurvivesCompositionRecreation() {
        openEditor()
        compose.onNodeWithText("API key").performTextReplacement("draft-key")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("API key").assertTextContains("draft-key")
        assertEquals("saved-key", runBlocking { search.loadEngine("keyed engine").assertSuccess().apiKey })
    }

    @Test fun savingFromTheEditorNavigatesOnceAndPersistsTheKey() {
        runBlocking { search.saveEngine("keyed engine", "saved-key", true).assertSuccess() }
        val model = fixtureSearchEngine(search, destination.engineId, destination.adding)
        store.put("retained-editor", model)
        restoration.setContent {
            MaterialTheme {
                SearchEngineScreen(destination, {}, { saved.incrementAndGet() }, model = model)
            }
        }
        compose.waitUntil { model.state.value !is SearchEngineUiState.Loading }
        compose.onNodeWithText("API key").performTextReplacement("retained-key")
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("retained-key", runBlocking { search.loadEngine("keyed engine").assertSuccess().apiKey })
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(1, saved.get()) }
    }

}
