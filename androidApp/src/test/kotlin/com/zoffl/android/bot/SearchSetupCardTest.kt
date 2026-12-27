package com.zoffl.android.bot

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every


import com.zoffl.android.bot.gateway.search.SearchEngineCatalogue

import android.app.Application

import io.mockk.mockk
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.readiness.Readiness
import kotlinx.coroutines.Dispatchers


import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.TestApp as App
import kotlinx.coroutines.runBlocking
import org.junit.Assert.fail
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class SearchSetupCardTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)
    @get:Rule val directory = TemporaryFolder()
    private val service = TestComponents(TestComponentState(device = fixtureDevice(true),
        credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog())))
    private val search by lazy { StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(Dispatchers.IO)),
            SearchEngineCatalogue(InstrumentationRegistry.getInstrumentation().targetContext, mockDispatchers(Dispatchers.IO)), mockDispatchers()) }
    private fun open() {
        compose.setContent { App(components = service, search = search, onSend = {}) }
        compose.waitUntil {
            when (val current = search.state.value) {
                is Readiness.Ready -> true
                is Readiness.Partial -> current.state is SearchSetupState.NeedsDefault
                Readiness.Loading, Readiness.NotSetUp -> false
            }
        }
    }

    @Test fun setupCardOpensSettingsAndHidesAfterSavingADefault() {
        open()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.onNodeWithText("Choose a default search engine so bots can search the web.").assertIsDisplayed()
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Web search").assertIsDisplayed()
        compose.onNodeWithText("No engines added yet").assertIsDisplayed()
        compose.onNodeWithText("Add search engine").performClick()
        compose.waitUntil { compose.onAllNodesWithText("Brave Search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Brave Search").performClick()
        compose.onNodeWithText("API key").performTextReplacement("fixture-key")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Default search engine").assertIsDisplayed()
        when (val current = search.state.value) {
            is Readiness.Ready -> assertEquals("braveapi", current.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("Saving a default must make search ready.")
        }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("New project").assertIsDisplayed()
        compose.onNode(hasText("Set up web search") and hasClickAction()).assertDoesNotExist()

        runBlocking { search.deleteEngine("braveapi").assertSuccess() }
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
    }

    @Test fun savedDefaultDoesNotShowSetupOnHome() {
        runBlocking { search.saveEngine("braveapi", "fixture-key", true).assertSuccess() }
        open()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNode(hasText("Set up web search") and hasClickAction()).assertDoesNotExist()
    }

    @Test fun setupCardRemainsAvailableBeforeModelSetup() {
        service.update { it.copy(providers = Readiness.NotSetUp) }
        open()
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Web search").assertIsDisplayed()
    }
}
