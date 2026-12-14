package com.zoffl.mybot.search

import io.mockk.every

import io.mockk.mockk

import com.zoffl.mybot.fixtures.fixtureSearchCatalogue

import android.app.Application

import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.mybot.stateful.search.DefaultSearchEngine
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.engines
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import com.zoffl.mybot.stateful.search.SearchConfiguration
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSetupState

class WebSearchTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(
        SearchEngine("new free engine", "New Free Engine", false, false),
        SearchEngine("new paid engine", "New Paid Engine", true, true),
        SearchEngine("optional key engine", "Optional Key Engine", true, false),
    )
    private val search by lazy { StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher),
        fixtureSearchCatalogue(catalogue)) }
    private fun assertReady(service: StoredWebSearch = search): SearchPreferences =
        assertIs<Readiness.Ready<SearchPreferences>>(service.state.value).state
    private fun assertPartial(service: StoredWebSearch = search): SearchSetupState =
        assertIs<Readiness.Partial<SearchSetupState>>(service.state.value).state

    @Test fun readinessTracksLoadingSetupAndDefaultRemoval() = runTest(dispatcher) {
        assertEquals(Readiness.Loading, search.state.value)
        search.load().assertSuccess()
        assertNotNull(assertPartial().settings)
        search.saveEngine("new free engine", "", true).assertSuccess()
        assertEquals("new free engine", assertReady().defaultEngine)
        search.deleteEngine("new free engine").assertSuccess()
        assertNotNull(assertPartial().settings)
    }

    @Test fun settingsExposeOnlySavedProviders() = runTest(dispatcher) {
        search.load().assertSuccess()
        val preferences = assertNotNull(assertPartial().settings)
        assertTrue(preferences.providers.isEmpty())
        assertTrue(preferences.engines.isEmpty())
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
        assertNull(assertPartial().settings)
        assertEquals("Could not load search settings.", assertPartial().error)
        assertEquals("invalid-json", file.readText())
        file.writeText("{}")
        search.load().assertSuccess()
        assertNull(assertPartial().error)
        assertNotNull(assertPartial().settings)
    }

    @Test fun savedIdsUseDisplayNamesFromTheBundledCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"},"defaultEngine":"new paid engine"}""")
        search.load().assertSuccess()
        val preferences = assertReady()
        assertEquals("New Paid Engine", preferences.settings.providers.single().displayName)
        assertEquals("new paid engine", preferences.defaultEngine)
        assertEquals(setOf("new paid engine"), preferences.settings.engines)
        search.load().assertSuccess()
        assertEquals(preferences, assertReady())
        assertFalse(File(directory.root, "search.json").readText().contains("New Paid Engine"))
    }

    @Test fun failedEngineValidationDoesNotAddAProviderToSettings() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "", true).assertFailure()
        search.load().assertSuccess()
        assertTrue(assertNotNull(assertPartial().settings).providers.isEmpty())
        assertTrue(assertNotNull(assertPartial().settings).engines.isEmpty())
    }

    @Test fun agentConfigurationContainsOnlyTheCurrentDefaultAndItsKey() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "first-key", true).assertSuccess()
        search.saveEngine("optional key engine", "other-key", false).assertSuccess()
        assertEquals(setOf("new paid engine", "optional key engine"), assertReady().settings.engines)
        assertEquals(DefaultSearchEngine("new paid engine", "first-key"), search.readDefaultEngine().assertSuccess())
        search.saveEngine("new free engine", "", true).assertSuccess()
        assertEquals(DefaultSearchEngine("new free engine", null), search.readDefaultEngine().assertSuccess())
    }

    @Test fun editingKeyPreservesOtherKeysAndPublishesOnlyKeyPresence() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "first-key", true).assertSuccess()
        search.saveEngine("optional key engine", "other-key", false).assertSuccess()
        search.saveEngine("new paid engine", "replacement-key", false).assertSuccess()
        val preferences = assertReady()
        assertEquals("replacement-key", search.readApiKey("new paid engine").assertSuccess())
        assertEquals("other-key", search.readApiKey("optional key engine").assertSuccess())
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
        assertEquals("", search.readApiKey("new paid engine").assertSuccess())
        search.deleteEngine("new free engine").assertSuccess()
        assertTrue(assertNotNull(assertPartial().settings).engines.isEmpty())
        assertNotNull(assertPartial().settings)
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
    }

    @Test fun invalidRequiredKeysAndUnknownChoicesDoNotOverwriteSavedValues() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        for ((id, key) in listOf("new paid engine" to "", "new paid engine" to "key\nunsafe", "unknown" to "key")) {
            search.saveEngine(id, key, true).assertFailure()
            assertEquals(setOf("new free engine"), assertReady().settings.engines)
        }
        search.saveEngine("optional key engine", "", false).assertSuccess()
        assertFalse("optional key engine" in assertReady().settings.configuredKeys)
        search.saveEngine("optional key engine", "optional-secret", false).assertSuccess()
        search.saveEngine("optional key engine", "", false).assertSuccess()
        assertEquals("", search.readApiKey("optional key engine").assertSuccess())
    }

    @Test fun failedWriteKeepsSavedKeyDefaultAndPublishedState() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "saved-key", true).assertSuccess()
        val before = search.state.value
        File(directory.root, "search.json.tmp").mkdir()
        search.saveEngine("new paid engine", "replacement-key", true).assertFailure()
        assertEquals("saved-key", search.readApiKey("new paid engine").assertSuccess())
        assertEquals(before, search.state.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun savePublishesOnlyTheFinalSettingsAfterReadingAnExternalEdit() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        File(directory.root, "search.json").writeText(appJson.encodeToString(SearchConfiguration(
            setOf("new paid engine"), mapOf("new paid engine" to "external-key"), "new paid engine")))
        val defaults = mutableListOf<String?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            search.state.collect { state -> defaults += (state as? Readiness.Ready)?.state?.defaultEngine }
        }

        search.saveEngine("optional key engine", "", true).assertSuccess()

        assertEquals(listOf<String?>("new free engine", "optional key engine"), defaults)
        assertEquals(setOf("new paid engine", "optional key engine"), assertReady().settings.engines)
    }

    @Test fun savedConfigurationWithoutNewDefaultRetainsKeysAndRequiresSelection() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"}}""")
        search.load().assertSuccess()
        assertEquals(setOf("new paid engine"), assertNotNull(assertPartial().settings).engines)
        assertEquals("saved-key", search.readApiKey("new paid engine").assertSuccess())
        assertNotNull(assertPartial().settings)
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
        search.saveEngine("new paid engine", search.readApiKey("new paid engine").assertSuccess(), true).assertSuccess()
        search.readDefaultEngine().assertSuccess()
    }

    @Test fun anUnsavedDefaultCannotProduceReadyConfiguration() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":[],"defaultEngine":"missing"}""")
        search.load().assertSuccess()
        assertTrue(assertNotNull(assertPartial().settings).engines.isEmpty())
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
    }

    @Test fun corruptSettingsRejectConfigurationRequestsWithoutLeakingDetails() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"apiKeys":{"engine":"private-key"}""")
        search.readApiKey("new free engine").assertFailure()
        search.deleteEngine("new free engine").assertFailure()
        assertEquals(DefaultSearchEngineFailure.SettingsUnreadable, search.readDefaultEngine().assertFailure())
    }

    @Test fun aFileChangedAfterLoadingIsRevalidatedByEachOperation() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        File(directory.root, "search.json").writeText("{")
        search.readApiKey("new free engine").assertFailure()
        search.saveEngine("new free engine", "", true).assertFailure()
        search.deleteEngine("new free engine").assertFailure()
        assertEquals(DefaultSearchEngineFailure.SettingsUnreadable, search.readDefaultEngine().assertFailure())
        assertNull(assertPartial().settings)
        assertEquals("{", File(directory.root, "search.json").readText())
    }

    @Test fun aFileInPlaceOfTheSettingsDirectoryReturnsAWriteFailure() = runTest(dispatcher) {
        val local = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.newFile() }, dispatcher),
            fixtureSearchCatalogue(catalogue))
        local.saveEngine("new free engine", "", true).assertFailure()
        assertTrue(assertNotNull(assertPartial(local).settings).engines.isEmpty())
    }

    @Test fun unsupportedDefaultIsHiddenAndAddingASupportedDefaultPreservesTheOldEntry() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        val original = """{"engines":["old engine"],"apiKeys":{"old engine":"old-key"},"defaultEngine":"old engine"}"""
        file.writeText(original)
        search.load().assertSuccess()
        assertTrue(assertNotNull(assertPartial().settings).engines.isEmpty())
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
        assertEquals(original, file.readText())
        search.saveEngine("new paid engine", "new-key", false).assertSuccess()
        assertEquals("new paid engine", assertReady().defaultEngine)
        assertEquals(setOf("new paid engine"), assertReady().settings.engines)
        assertEquals("old-key", appJson.decodeFromString<SearchConfiguration>(file.readText()).apiKeys["old engine"])
    }

    @Test fun requiredProviderWithAnInvalidSavedKeyStaysVisibleButCannotSearch() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        for (apiKeys in listOf(emptyMap(), mapOf("new paid engine" to " "), mapOf("new paid engine" to "bad\nkey"))) {
            file.writeText(appJson.encodeToString(SearchConfiguration(setOf("new paid engine"), apiKeys, "new paid engine")))
            assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
            assertEquals(setOf("new paid engine"), assertNotNull(assertPartial().settings).engines)
        }
        search.saveEngine("new paid engine", "valid-key", true).assertSuccess()
        assertEquals(DefaultSearchEngine("new paid engine", "valid-key"), search.readDefaultEngine().assertSuccess())
    }

}
