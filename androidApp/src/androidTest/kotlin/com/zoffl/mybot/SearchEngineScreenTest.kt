package com.zoffl.mybot

import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.result.assertSuccess

import kotlin.IgnorableReturnValue
import com.zoffl.mybot.result.Result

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
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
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
    private val search by lazy { WebSearch(directory.root, Dispatchers.IO, { catalogue.associate { it.id to it.displayName } }) { Result.Success(appJson.encodeToJsonElement(catalogue)) } }
    private val saved = AtomicInteger()
    private val backed = AtomicInteger()

    @IgnorableReturnValue
    private fun openEditor(): SearchEngineViewModel {
        runBlocking {
            search.saveEngine("free engine", "", true).assertSuccess()
            search.saveEngine("keyed engine", "saved-key", false).assertSuccess()
        }
        val model = SearchEngineViewModel(search, destination.engineId, destination.adding)
        store.put("editor", model)
        restoration.setContent {
            MaterialTheme {
                BackHandler { backed.incrementAndGet() }
                SearchEngineScreen(destination, { backed.incrementAndGet() }, { saved.incrementAndGet() },
                    settings = search, model = model)
            }
        }
        compose.waitUntil { !model.state.value.busy }
        return model
    }

    @After fun close() { store.clear() }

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
        val model = SearchEngineViewModel(search, destination.engineId, destination.adding)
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
                    SearchEngineScreen(destination, {}, onSaved, settings = search, model = model)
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
