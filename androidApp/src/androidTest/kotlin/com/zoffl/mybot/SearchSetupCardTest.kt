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
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlinx.coroutines.Dispatchers


import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.TestApp as App
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.fail
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SearchSetupCardTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()
    private val service = TestComponents(TestComponentState(device = fixtureDevice(true),
        credentialStatus = storedScreenCredential(), providers = fixtureProvider(authenticatedModelCatalog())))
    private val catalogue = listOf(SearchEngine("fixture", "Fixture Engine", true, false, false))
    private val search by lazy { StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, Dispatchers.IO,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { catalogue.associate { it.id to it.displayName } }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
        Result.Success(appJson.encodeToJsonElement(catalogue))
    }
            }; request(firstArg<JsonObject>()) } }) }
    private fun open() {
        compose.setContent { App(components = service, search = search, onSend = {}) }
        compose.waitUntil {
            when (val current = search.state.value) {
                is Readiness.Ready -> true
                is Readiness.Partial -> current.state.settings != null
                Readiness.Loading, Readiness.NotSetUp -> false
            }
        }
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
        when (val current = search.state.value) {
            is Readiness.Ready -> assertEquals("fixture", current.state.defaultEngine)
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> fail("Saving a default must make search ready.")
        }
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
        service.update { it.copy(providers = Readiness.NotSetUp) }
        open()
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Web search").assertIsDisplayed()
    }
}
