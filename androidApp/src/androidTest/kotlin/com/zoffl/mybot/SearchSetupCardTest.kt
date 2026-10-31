package com.zoffl.mybot

import kotlinx.coroutines.Dispatchers


import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.TestApp as App
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchSetupCardTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()
    private val service = TestComponents(TestComponentState(deviceControlConnected = true,
        credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog()))
    private val catalogue = listOf(SearchEngine("fixture", "Fixture Engine", true, false, false))
    private val search by lazy { WebSearch(directory.root, Dispatchers.IO, { catalogue.associate { it.id to it.displayName } }) {
        Result.Success(appJson.encodeToJsonElement(catalogue))
    } }
    private fun open() {
        compose.setContent { App(components = service, search = search, onSend = {}) }
        compose.waitUntil { search.state.value.loaded }
    }

    @Test fun setupCardOpensSettingsAndHidesAfterSavingADefault() {
        open()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Web search").assertIsDisplayed()
        compose.onNodeWithText("No engines added yet").assertIsDisplayed()
        compose.onNodeWithText("Add search engine").performClick()
        compose.onNodeWithText("Fixture Engine").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Default search engine").assertIsDisplayed()
        assertEquals("fixture", search.state.value.defaultEngine)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithContentDescription("New project").assertIsDisplayed()
        compose.onNode(hasText("Set up web search") and hasClickAction()).assertDoesNotExist()

        runBlocking { search.deleteEngine("fixture").assertSuccess() }
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
    }

    @Test fun savedDefaultDoesNotShowSetupOnHome() {
        runBlocking { search.saveEngine("fixture", "", true).assertSuccess() }
        open()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNode(hasText("Set up web search") and hasClickAction()).assertDoesNotExist()
    }

    @Test fun setupCardRemainsAvailableBeforeModelSetup() {
        service.update { it.copy(providerCatalog = null, modelReadiness = FixtureModelReadiness.Unavailable) }
        open()
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Web search").assertIsDisplayed()
    }
}
