package com.zoffl.mybot

import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.device.AdbSetupState

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.search.SearchEngine
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.ModelReadiness
import com.zoffl.mybot.ui.adb.PairingStatus
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class SearchSetupCardTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val directory = TemporaryFolder()
    private val store = ViewModelStore()
    private val service = AppStateService(AppState(deviceControlConnected = true,
        credentialStatus = storedScreenCredential(), providerCatalog = authenticatedModelCatalog()))
    private val catalogue = listOf(SearchEngine("fixture", "Fixture Engine", true, false, false))
    private val search by lazy { WebSearch(directory.root, service, Dispatchers.IO, { catalogue.associate { it.id to it.displayName } }) {
        Result.Success(appJson.encodeToJsonElement(catalogue))
    } }
    private fun appState() = service
    private fun webSearch() = search
    private val container by lazy { koinApplication { modules(viewModelModule(), module {
        singleOf(::appState)
        singleOf(::webSearch)
    }) } }

    private fun open() {
        val adb = AdbSetupViewModel(SavedStateHandle(), service, MutableStateFlow(AdbSetupState()), MutableStateFlow(PairingStatus("")))
        store.put("adb", adb)
        compose.setContent { KoinIsolatedContext(container) { App(adbSetupModel = adb) } }
        compose.waitUntil { service.state.value.searchSettings.loaded }
    }

    @After fun close() { store.clear(); container.close() }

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
        assertEquals("fixture", service.state.value.searchSettings.defaultEngine)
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
        service.update { it.copy(providerCatalog = null, modelReadiness = ModelReadiness.Unavailable) }
        open()
        compose.onNode(hasText("Set up web search") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithText("Web search").assertIsDisplayed()
    }
}
