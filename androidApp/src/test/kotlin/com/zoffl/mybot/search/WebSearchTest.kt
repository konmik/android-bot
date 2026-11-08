package com.zoffl.mybot.search

import kotlinx.serialization.json.JsonElement

import kotlinx.serialization.json.JsonObject

import io.mockk.coEvery

import io.mockk.every

import io.mockk.mockk

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.readiness.Readiness
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSetupState

class WebSearchTest {
    @Test fun missingAndStructuredQueriesCannotStartSearchOrLoadSettings() = runTest(dispatcher) {
        for (args in listOf(JsonObject(emptyMap()), buildJsonObject { put("query", JsonNull) },
            buildJsonObject { put("query", JsonArray(emptyList())) },
            buildJsonObject { put("query", JsonObject(emptyMap())) })) {
            assertEquals("invalid_arguments", search.search(args).assertFailure().code)
        }
        assertEquals(Readiness.Loading, search.state.value)
        assertTrue(requests.isEmpty())
        assertFalse(File(directory.root, "search.json").exists())
    }

    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(
        SearchEngine("new free engine", "New Free Engine", true, false, false),
        SearchEngine("new paid engine", "New Paid Engine", false, true, true),
        SearchEngine("optional key engine", "Optional Key Engine", false, true, false),
    )
    private val requests = mutableListOf<JsonObject>()
    private val search by lazy { StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { catalogue.associate { it.id to it.displayName } } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val input = firstArg<JsonObject>(); requests += input
        Result.Success(if (input["operation"]?.jsonPrimitive?.content == "catalogue") appJson.encodeToJsonElement(catalogue) else JsonArray(emptyList())) } }) }
    private fun assertReady(service: StoredWebSearch = search): SearchPreferences =
        assertIs<Readiness.Ready<SearchPreferences>>(service.state.value).state
    private fun assertPartial(service: StoredWebSearch = search): SearchSetupState =
        assertIs<Readiness.Partial<SearchSetupState>>(service.state.value).state

    private fun query(text: String) = buildJsonObject { put("query", text) }

    @Test fun readinessTracksLoadingSetupAndDefaultRemoval() = runTest(dispatcher) {
        assertEquals(Readiness.Loading, search.state.value)
        search.load().assertSuccess()
        assertNotNull(assertPartial().settings)
        search.saveEngine("new free engine", "", true).assertSuccess()
        assertEquals("new free engine", assertReady().defaultEngine)
        search.deleteEngine("new free engine").assertSuccess()
        assertNotNull(assertPartial().settings)
    }

    @Test fun savedSettingsLoadWithoutCatalogueAndDemandedCatalogueIsCached() = runTest(dispatcher) {
        search.load().assertSuccess()
        val preferences = assertNotNull(assertPartial().settings)
        assertTrue(preferences.catalogue.isEmpty())
        assertFalse(preferences.catalogueLoaded)
        assertTrue(preferences.engines.isEmpty())
        search.load().assertSuccess()
        assertTrue(requests.isEmpty())
        search.loadCatalogue().assertSuccess()
        assertEquals(catalogue, assertNotNull(assertPartial().settings).catalogue)
        search.loadCatalogue().assertSuccess()
        assertTrue(assertNotNull(assertPartial().settings).catalogueLoaded)
        search.load().assertSuccess()
        search.saveEngine("new free engine", "", false).assertSuccess()
        assertEquals(1, requests.count { it["operation"]?.jsonPrimitive?.content == "catalogue" })
        assertEquals("new free engine", assertReady().defaultEngine)
    }

    @Test fun invalidSavedSettingsRemainFailuresWithoutPublishingOrOverwritingDefaults() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        file.writeText("invalid-json")
        search.load().assertFailure()
        search.loadCatalogue().assertFailure()
        search.saveEngine("new free engine", "", true).assertFailure()
        assertNull(assertPartial().settings)
        assertEquals("Could not load search settings.", assertPartial().error)
        assertEquals("invalid-json", file.readText())
        assertTrue(requests.isEmpty())
        file.writeText("{}")
        search.load().assertSuccess()
        assertNull(assertPartial().error)
        assertNotNull(assertPartial().settings)
    }

    @Test fun savedIdsUseCachedDisplayNamesWithoutStartingCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"},"defaultEngine":"new paid engine"}""")
        var nameLoads = 0
        val local = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { nameLoads++
            catalogue.associate { it.id to it.displayName } } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); error("Saved settings must not start Python") } })
        local.load().assertSuccess()
        val preferences = assertReady(local)
        assertEquals("New Paid Engine", preferences.settings.displayNames.getValue("new paid engine"))
        assertEquals("new paid engine", preferences.defaultEngine)
        assertEquals(setOf("new paid engine"), preferences.settings.engines)
        local.load().assertSuccess()
        assertEquals(preferences, assertReady(local))
        assertEquals(1, nameLoads)
        assertFalse(preferences.settings.catalogueLoaded)
        val saved = File(directory.root, "search.json").readText()
        assertFalse(saved.contains("New Paid Engine"))
    }

    @Test fun concurrentCatalogueDemandSharesOneSuccessfulLoad() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var loads = 0
        val cached = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { catalogue.associate { it.id to it.displayName } } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); loads++
            entered.complete(Unit)
            release.await()
            Result.Success(appJson.encodeToJsonElement(catalogue)) } })
        val first = async { cached.loadCatalogue().assertSuccess() }
        entered.await()
        val second = async { cached.loadCatalogue().assertSuccess() }
        release.complete(Unit)
        assertEquals(listOf(Unit, Unit), listOf(first, second).awaitAll())
        assertEquals(catalogue, assertNotNull(assertPartial(cached).settings).catalogue)
        assertEquals(1, loads)
    }

    @Test fun catalogueFailureCanRetryAndEmptyCatalogueIsCached() = runTest(dispatcher) {
        var loads = 0
        val cached = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { catalogue.associate { it.id to it.displayName } } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); if (++loads == 1) return@coAnswers Result.Failure("Unavailable")
            Result.Success(JsonArray(emptyList())) } })
        cached.load().assertSuccess()
        assertEquals(0, loads)
        cached.loadCatalogue().assertFailure()
        assertFalse(assertNotNull(assertPartial(cached).settings).catalogueLoaded)
        cached.loadCatalogue().assertSuccess()
        assertTrue(assertNotNull(assertPartial(cached).settings).catalogueLoaded)
        cached.loadCatalogue().assertSuccess()
        assertTrue(assertNotNull(assertPartial(cached).settings).catalogue.isEmpty())
        assertEquals(2, loads)
    }

    @Test fun failedEngineValidationKeepsSuccessfulCatalogueCache() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "", true).assertFailure()
        search.loadCatalogue().assertSuccess()
        assertTrue(assertNotNull(assertPartial().settings).catalogueLoaded)
        assertEquals(1, requests.size)
        assertTrue(assertNotNull(assertPartial().settings).engines.isEmpty())
    }

    @Test fun searchUsesOnlyDefaultAndItsKeyDespiteSeveralSavedEngines() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "first-key", true).assertSuccess()
        search.saveEngine("optional key engine", "other-key", false).assertSuccess()
        assertEquals(setOf("new paid engine", "optional key engine"), assertReady().settings.engines)
        search.search(query("A search")).assertSuccess()
        val sent = requests.last().getValue("configuration").jsonObject
        assertEquals(listOf("new paid engine"), sent.getValue("engines").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf("new paid engine"), sent.getValue("apiKeys").jsonObject.keys)
        assertEquals("other-key", search.readApiKey("optional key engine").assertSuccess())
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
        assertEquals("search_not_configured", search.search(query("A search")).assertFailure().code)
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

    @Test fun savedConfigurationWithoutNewDefaultRetainsKeysAndRequiresSelection() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"}}""")
        search.load().assertSuccess()
        assertEquals(setOf("new paid engine"), assertNotNull(assertPartial().settings).engines)
        assertEquals("saved-key", search.readApiKey("new paid engine").assertSuccess())
        assertNotNull(assertPartial().settings)
        assertEquals("search_not_configured", search.search(query("A search")).assertFailure().code)
        search.saveEngine("new paid engine", search.readApiKey("new paid engine").assertSuccess(), true).assertSuccess()
        search.search(query("A search")).assertSuccess()
    }

    @Test fun anUnsavedDefaultCannotProduceReadyConfiguration() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":[],"defaultEngine":"missing"}""")
        search.load().assertSuccess()
        assertTrue(assertNotNull(assertPartial().settings).engines.isEmpty())
        assertEquals("search_not_configured", search.search(query("A search")).assertFailure().code)
        assertTrue(requests.isEmpty())
    }

    @Test fun queriesAreValidatedBeforeRequestsAndSupportUnicode() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        search.search(query("\uD83D\uDE00".repeat(128))).assertSuccess()
        val before = requests.size
        for (text in listOf("", "  ", "\uD83D\uDE00".repeat(129))) {
            assertEquals("invalid_arguments", search.search(query(text)).assertFailure().code)
        }
        assertEquals(before, requests.size)
        search.search(buildJsonObject { put("query", 7) }).assertFailure()
    }

    @Test fun failuresConcealDetailsAndCancellationPropagates() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        val failing = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { catalogue.associate { it.id to it.displayName } } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); Result.Failure("private-key") } })
        assertFalse(failing.search(query("A search")).assertFailure().message.orEmpty().contains("private-key"))
        val cancelled = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { catalogue.associate { it.id to it.displayName } } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); throw CancellationException() } })
        assertFailsWith<CancellationException> { cancelled.search(query("A search")) }
    }
    @Test fun corruptSettingsRejectEveryOperationAndSearchDoesNotLeakDetails() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("{")
        search.readApiKey("new free engine").assertFailure()
        search.deleteEngine("new free engine").assertFailure()
        assertEquals("search_failed", search.search(query("Example")).assertFailure().code)
        assertTrue(requests.isEmpty())
    }

    @Test fun aFileChangedAfterLoadingIsRevalidatedByEachOperation() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        File(directory.root, "search.json").writeText("{")
        search.readApiKey("new free engine").assertFailure()
        search.saveEngine("new free engine", "", true).assertFailure()
        search.deleteEngine("new free engine").assertFailure()
        assertEquals("search_failed", search.search(query("Example")).assertFailure().code)
        assertNull(assertPartial().settings)
        assertEquals("{", File(directory.root, "search.json").readText())
    }

    @Test fun unavailableDisplayNamesCanRetryWithoutChangingSavedConfiguration() = runTest(dispatcher) {
        for (message in listOf<String?>("Asset is unavailable", null)) {
            var fail = true
            val local = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { if (fail) throw IOException(message)
                mapOf("new free engine" to "New Free Engine") } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); Result.Success(appJson.encodeToJsonElement(catalogue)) } })
            local.load().assertFailure()
            assertNull(assertPartial(local).settings)
            fail = false
            local.load().assertSuccess()
            assertNotNull(assertPartial(local).settings)
            assertFalse(File(directory.root, "search.json").exists())
        }
    }

    @Test fun invalidCatalogueCanRetryAndDoesNotReplaceSavedEngines() = runTest(dispatcher) {
        var invalid = true
        val local = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { emptyMap() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); Result.Success(if (invalid) JsonObject(emptyMap()) else appJson.encodeToJsonElement(catalogue)) } })
        local.loadCatalogue().assertFailure()
        assertFalse(assertNotNull(assertPartial(local).settings).catalogueLoaded)
        local.saveEngine("new free engine", "", true).assertFailure()
        invalid = false
        local.loadCatalogue().assertSuccess()
        local.saveEngine("new free engine", "", true).assertSuccess()
        assertEquals("new free engine", assertReady(local).defaultEngine)
    }

    @Test fun aFileInPlaceOfTheSettingsDirectoryReturnsAWriteFailure() = runTest(dispatcher) {
        val local = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.newFile() }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { emptyMap() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); Result.Success(appJson.encodeToJsonElement(catalogue)) } })
        local.saveEngine("new free engine", "", true).assertFailure()
        assertTrue(assertNotNull(assertPartial(local).settings).engines.isEmpty())
    }

}
