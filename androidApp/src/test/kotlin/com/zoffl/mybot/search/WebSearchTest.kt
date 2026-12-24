package com.zoffl.mybot.search

import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.mockDispatchers
import io.mockk.every

import io.mockk.mockk

import com.zoffl.mybot.fixtures.fixtureSearchCatalogue

import android.app.Application

import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.mybot.stateful.search.DefaultSearchEngine
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.searchEngineIds
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.readiness.Readiness
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertIs
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchSetupState
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class WebSearchTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(
        SearchEngine("new free engine", "New Free Engine", false, false),
        SearchEngine("new paid engine", "New Paid Engine", true, true),
        SearchEngine("optional key engine", "Optional Key Engine", true, false),
    )
    private fun mockApp(dir: File): Application = mockk {
        every { noBackupFilesDir } returns dir
        every { getString(R.string.search_settings_error_load) } returns "Could not load search settings."
        every { getString(R.string.search_settings_error_save) } returns "Could not save search engine settings."
    }
    private val search by lazy { StoredWebSearch(SearchSettingsStore(mockApp(directory.root), mockDispatchers(dispatcher)),
        fixtureSearchCatalogue(catalogue), mockDispatchers()) }
    private fun assertReady(service: StoredWebSearch = search): SearchPreferences =
        assertIs<Readiness.Ready<SearchPreferences>>(service.state.value).state
    private fun assertPartial(service: StoredWebSearch = search): SearchSetupState =
        assertIs<Readiness.Partial<SearchSetupState>>(service.state.value).state
    private fun assertNeedsDefault(service: StoredWebSearch = search): SearchSettings =
        assertIs<SearchSetupState.NeedsDefault>(assertPartial(service)).settings
    private fun assertFailed(service: StoredWebSearch = search): String =
        assertIs<SearchSetupState.Failed>(assertPartial(service)).error

    @Test fun readinessTracksLoadingSetupAndDefaultRemoval() = runTest(dispatcher) {
        assertEquals(Readiness.Loading, search.state.value)
        search.load().assertSuccess()
        assertNeedsDefault()
        search.saveEngine("new free engine", "", true).assertSuccess()
        assertEquals("new free engine", assertReady().defaultEngine)
        search.deleteEngine("new free engine").assertSuccess()
        assertNeedsDefault()
    }

    @Test fun settingsExposeOnlySavedProviders() = runTest(dispatcher) {
        search.load().assertSuccess()
        val preferences = assertNeedsDefault()
        assertTrue(preferences.providers.isEmpty())
        assertTrue(searchEngineIds(preferences).isEmpty())
        search.load().assertSuccess()
        search.saveEngine("new free engine", "", false).assertSuccess()
        assertEquals("new free engine", assertReady().defaultEngine)
        assertEquals(listOf(catalogue.first()), assertReady().settings.providers)
    }

    @Test fun invalidSavedSettingsRemainFailuresWithoutPublishingOrOverwritingDefaults() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        file.writeText("invalid-json")
        search.load().assertFailure()
        search.saveEngine("new free engine", "", true).assertFailure()
        assertEquals("Could not load search settings.", assertFailed())
        assertEquals("invalid-json", file.readText())
        file.writeText("{}")
        search.load().assertSuccess()
        assertNeedsDefault()
    }

    @Test fun savedIdsUseDisplayNamesFromTheBundledCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"},"defaultEngine":"new paid engine"}""")
        search.load().assertSuccess()
        val preferences = assertReady()
        assertEquals("New Paid Engine", preferences.settings.providers.single().displayName)
        assertEquals("new paid engine", preferences.defaultEngine)
        assertEquals(setOf("new paid engine"), searchEngineIds(preferences.settings))
        search.load().assertSuccess()
        assertEquals(preferences, assertReady())
        assertFalse(File(directory.root, "search.json").readText().contains("New Paid Engine"))
    }

    @Test fun failedEngineValidationDoesNotAddAProviderToSettings() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "", true).assertFailure()
        search.load().assertSuccess()
        assertTrue(assertNeedsDefault().providers.isEmpty())
        assertTrue(searchEngineIds(assertNeedsDefault()).isEmpty())
    }

    @Test fun agentConfigurationContainsOnlyTheCurrentDefaultAndItsKey() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "first-key", true).assertSuccess()
        search.saveEngine("optional key engine", "other-key", false).assertSuccess()
        assertEquals(setOf("new paid engine", "optional key engine"), searchEngineIds(assertReady().settings))
        assertEquals(DefaultSearchEngine("new paid engine", "first-key"), search.readDefaultEngine().assertSuccess())
        search.saveEngine("new free engine", "", true).assertSuccess()
        assertEquals(DefaultSearchEngine("new free engine", null), search.readDefaultEngine().assertSuccess())
    }

    @Test fun editingKeyPreservesOtherKeysAndPublishesOnlyKeyPresence() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "first-key", true).assertSuccess()
        search.saveEngine("optional key engine", "other-key", false).assertSuccess()
        search.saveEngine("new paid engine", "replacement-key", false).assertSuccess()
        val preferences = assertReady()
        assertEquals("replacement-key", search.loadEngine("new paid engine", includeApiKey = true).assertSuccess().apiKey)
        assertEquals("other-key", search.loadEngine("optional key engine", includeApiKey = true).assertSuccess().apiKey)
        assertEquals(setOf("new paid engine", "optional key engine"), preferences.settings.configuredKeys)
        assertFalse(search.state.value.toString().contains("replacement-key"))
        assertEquals("new paid engine", preferences.defaultEngine)
    }

    @Test fun defaultChangesAndDeletionRemoveKeysAndPersistReplacement() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", false).assertSuccess()
        search.saveEngine("new paid engine", "secret", true).assertSuccess()
        assertEquals("new paid engine", assertReady().defaultEngine)
        search.deleteEngine("new paid engine").assertSuccess()
        assertEquals("new free engine", assertReady().defaultEngine)
        assertEquals("", search.loadEngine("new paid engine", includeApiKey = true).assertSuccess().apiKey)
        search.deleteEngine("new free engine").assertSuccess()
        assertTrue(searchEngineIds(assertNeedsDefault()).isEmpty())
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
    }

    @Test fun invalidRequiredKeysAndUnknownChoicesDoNotOverwriteSavedValues() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        for ((id, key) in listOf("new paid engine" to "", "new paid engine" to "key\nunsafe", "unknown" to "key")) {
            search.saveEngine(id, key, true).assertFailure()
            assertEquals(setOf("new free engine"), searchEngineIds(assertReady().settings))
        }
        search.saveEngine("optional key engine", "", false).assertSuccess()
        assertFalse("optional key engine" in assertReady().settings.configuredKeys)
        search.saveEngine("optional key engine", "optional-secret", false).assertSuccess()
        search.saveEngine("optional key engine", "", false).assertSuccess()
        assertEquals("", search.loadEngine("optional key engine", includeApiKey = true).assertSuccess().apiKey)
    }

    @Test fun failedWriteKeepsSavedKeyDefaultAndPublishedState() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "saved-key", true).assertSuccess()
        val before = search.state.value
        File(directory.root, "search.json.tmp").mkdir()
        search.saveEngine("new paid engine", "replacement-key", true).assertFailure()
        assertEquals("saved-key", search.loadEngine("new paid engine", includeApiKey = true).assertSuccess().apiKey)
        assertEquals(before, search.state.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun savePublishesOnlyTheFinalSettingsAfterReadingAnExternalEdit() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        File(directory.root, "search.json").writeText(
            """{"engines":["new paid engine"],"apiKeys":{"new paid engine":"external-key"},"defaultEngine":"new paid engine"}""")
        val defaults = mutableListOf<String?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            search.state.collect { state -> defaults += (state as? Readiness.Ready)?.state?.defaultEngine }
        }

        search.saveEngine("optional key engine", "", true).assertSuccess()

        assertEquals(listOf<String?>("new free engine", "optional key engine"), defaults)
        assertEquals(setOf("new paid engine", "optional key engine"), searchEngineIds(assertReady().settings))
    }

    @Test fun savedConfigurationWithoutNewDefaultRetainsKeysAndRequiresSelection() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"}}""")
        search.load().assertSuccess()
        assertEquals(setOf("new paid engine"), searchEngineIds(assertNeedsDefault()))
        assertEquals("saved-key", search.loadEngine("new paid engine", includeApiKey = true).assertSuccess().apiKey)
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
        search.saveEngine("new paid engine", search.loadEngine("new paid engine", includeApiKey = true).assertSuccess().apiKey, true).assertSuccess()
        search.readDefaultEngine().assertSuccess()
    }

    @Test fun anUnsavedDefaultCannotProduceReadyConfiguration() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":[],"defaultEngine":"missing"}""")
        search.load().assertSuccess()
        assertTrue(searchEngineIds(assertNeedsDefault()).isEmpty())
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
    }

    @Test fun corruptSettingsRejectConfigurationRequestsWithoutLeakingDetails() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"apiKeys":{"engine":"private-key"}""")
        search.loadEngine("new free engine", includeApiKey = true).assertFailure()
        search.deleteEngine("new free engine").assertFailure()
        assertEquals(DefaultSearchEngineFailure.SettingsUnreadable, search.readDefaultEngine().assertFailure())
    }

    @Test fun aFileChangedAfterLoadingIsRevalidatedByEachOperation() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        File(directory.root, "search.json").writeText("{")
        search.loadEngine("new free engine", includeApiKey = true).assertFailure()
        search.saveEngine("new free engine", "", true).assertFailure()
        search.deleteEngine("new free engine").assertFailure()
        assertEquals(DefaultSearchEngineFailure.SettingsUnreadable, search.readDefaultEngine().assertFailure())
        assertFailed()
        assertEquals("{", File(directory.root, "search.json").readText())
    }

    @Test fun aFileInPlaceOfTheSettingsDirectoryReturnsAWriteFailure() = runTest(dispatcher) {
        val local = StoredWebSearch(SearchSettingsStore(mockApp(directory.newFile()), mockDispatchers(dispatcher)),
            fixtureSearchCatalogue(catalogue), mockDispatchers())
        local.saveEngine("new free engine", "", true).assertFailure()
        assertTrue(searchEngineIds(assertNeedsDefault(local)).isEmpty())
    }

    @Test fun unsupportedDefaultIsHiddenAndAddingASupportedDefaultPreservesTheOldEntry() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        val original = """{"engines":["old engine"],"apiKeys":{"old engine":"old-key"},"defaultEngine":"old engine"}"""
        file.writeText(original)
        search.load().assertSuccess()
        assertTrue(searchEngineIds(assertNeedsDefault()).isEmpty())
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
        assertEquals(original, file.readText())
        search.saveEngine("new paid engine", "new-key", false).assertSuccess()
        assertEquals("new paid engine", assertReady().defaultEngine)
        assertEquals(setOf("new paid engine"), searchEngineIds(assertReady().settings))
        assertEquals("old-key", appJson.parseToJsonElement(file.readText()).jsonObject["apiKeys"]?.jsonObject?.get("old engine")?.jsonPrimitive?.content)
    }

    @Test fun requiredProviderWithAnInvalidSavedKeyStaysVisibleButCannotSearch() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        for (apiKeys in listOf(emptyMap(), mapOf("new paid engine" to " "), mapOf("new paid engine" to "bad\nkey"))) {
            file.writeText(buildJsonObject {
                put("engines", buildJsonArray { add("new paid engine") })
                put("apiKeys", buildJsonObject { apiKeys.forEach { (k, v) -> put(k, v) } })
                put("defaultEngine", "new paid engine")
            }.toString())
            assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
            assertEquals(setOf("new paid engine"), searchEngineIds(assertNeedsDefault()))
        }
        search.saveEngine("new paid engine", "valid-key", true).assertSuccess()
        assertEquals(DefaultSearchEngine("new paid engine", "valid-key"), search.readDefaultEngine().assertSuccess())
    }

}
