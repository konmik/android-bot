package com.zoffl.mybot

import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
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
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.pressBack
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.SettingsPhase
import com.zoffl.mybot.ui.settings.SettingsUiState
import com.zoffl.mybot.ui.settings.SettingsViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineScreen
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchEngineScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()
    private val store = ViewModelStore()
    private val restoration by lazy { StateRestorationTester(compose) }
    private val destination = SettingsDestination.SearchEditor("keyed engine", false)
    private val service = AppStateService(AppState(settings = SettingsUiState(page = destination, phase = SettingsPhase.Editing)))
    private val catalogue = listOf(SearchEngine("free engine", "Free Engine", true, false, false), SearchEngine("keyed engine", "Keyed Engine", false, true, true))
    private val search by lazy { WebSearch(directory.root, service, { catalogue.associate { it.id to it.displayName } }) { appJson.encodeToJsonElement(catalogue) } }
    private val navigation = SettingsViewModel(service)
    private val saved = AtomicInteger()
    private val backed = AtomicInteger()

    private fun openEditor(): SearchEngineViewModel {
        runBlocking {
            search.saveEngine("free engine", "", true)
            search.saveEngine("keyed engine", "saved-key", false)
        }
        val model = SearchEngineViewModel(search, destination.engineId, destination.adding)
        store.put("editor", model)
        restoration.setContent {
            MaterialTheme {
                BackHandler { navigation.providerBack() }
                SearchEngineScreen(destination, { backed.incrementAndGet() }, { saved.incrementAndGet() },
                    navigation::setSearchEditorBack, settings = search, model = model)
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
        assertEquals("replacement-key", runBlocking { search.readApiKey("keyed engine") })
        assertEquals("keyed engine", service.state.value.searchSettings.defaultEngine)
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
        assertEquals("saved-key", runBlocking { search.readApiKey("keyed engine") })
    }

    @Test fun deletingEngineRequiresSeparateConfirmationAndCancelPreservesKey() {
        openEditor()
        compose.onNodeWithText("Keyed Engine").assertIsDisplayed()
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete Keyed Engine?").assertIsDisplayed()
        compose.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        assertEquals("saved-key", runBlocking { search.readApiKey("keyed engine") })
        compose.onNodeWithText("Delete engine").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil { saved.get() == 1 }
        assertEquals("", runBlocking { search.readApiKey("keyed engine") })
        assertTrue("keyed engine" !in service.state.value.searchSettings.engines)
    }
    @Test fun editorDraftSurvivesCompositionRecreation() {
        openEditor()
        compose.onNodeWithText("API key").performTextReplacement("draft-key")
        closeSoftKeyboard()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("API key").assertTextContains("draft-key")
        assertEquals("saved-key", runBlocking { search.readApiKey("keyed engine") })
    }

}
