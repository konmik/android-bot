package com.zoffl.mybot.search

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.readiness.Readiness
import java.io.File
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

class WebSearchTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(
        SearchEngine("new free engine", "New Free Engine", true, false, false),
        SearchEngine("new paid engine", "New Paid Engine", false, true, true),
        SearchEngine("optional key engine", "Optional Key Engine", false, true, false),
    )
    private val requests = mutableListOf<JsonObject>()
    private val search by lazy { WebSearch(directory.root, dispatcher, { catalogue.associate { it.id to it.displayName } }) { input ->
        requests += input
        Result.Success(if (input["operation"]?.jsonPrimitive?.content == "catalogue") appJson.encodeToJsonElement(catalogue) else JsonArray(emptyList()))
    } }
    private fun query(text: String) = buildJsonObject { put("query", text) }

    @Test fun readinessTracksLoadingSetupAndDefaultRemoval() = runTest(dispatcher) {
        assertEquals(Readiness.Loading, search.state.value.readiness)
        search.load().assertSuccess()
        assertEquals(Readiness.NotSetUp, search.state.value.readiness)
        search.saveEngine("new free engine", "", true).assertSuccess()
        val ready = search.state.value.readiness
        assertTrue(ready is Readiness.Ready)
        assertEquals("new free engine", ready.state.defaultEngine)
        search.deleteEngine("new free engine").assertSuccess()
        assertEquals(Readiness.NotSetUp, search.state.value.readiness)
    }

    @Test fun savedSettingsLoadWithoutCatalogueAndDemandedCatalogueIsCached() = runTest(dispatcher) {
        val preferences = search.load().assertSuccess()
        assertTrue(preferences.loaded)
        assertTrue(preferences.catalogue.isEmpty())
        assertFalse(preferences.catalogueLoaded)
        assertTrue(preferences.engines.isEmpty())
        assertNull(preferences.defaultEngine)
        search.load().assertSuccess()
        assertTrue(requests.isEmpty())
        assertEquals(catalogue, search.loadCatalogue().assertSuccess().catalogue)
        assertTrue(search.loadCatalogue().assertSuccess().catalogueLoaded)
        search.load().assertSuccess()
        search.saveEngine("new free engine", "", false).assertSuccess()
        assertEquals(1, requests.count { it["operation"]?.jsonPrimitive?.content == "catalogue" })
        assertEquals("new free engine", search.state.value.defaultEngine)
    }

    @Test fun invalidSavedSettingsRemainFailuresWithoutPublishingOrOverwritingDefaults() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        file.writeText("invalid-json")
        search.load().assertFailure()
        search.loadCatalogue().assertFailure()
        search.saveEngine("new free engine", "", true).assertFailure()
        assertFalse(search.state.value.loaded)
        assertEquals(Readiness.NotSetUp, search.state.value.readiness)
        assertEquals("Could not load search settings.", search.state.value.error)
        assertEquals("invalid-json", file.readText())
        assertTrue(requests.isEmpty())
        file.writeText("{}")
        assertTrue(search.load().assertSuccess().loaded)
        assertNull(search.state.value.error)
        assertEquals(Readiness.NotSetUp, search.state.value.readiness)
    }

    @Test fun savedIdsUseCachedDisplayNamesWithoutStartingCatalogue() = runTest(dispatcher) {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"},"defaultEngine":"new paid engine"}""")
        var nameLoads = 0
        val local = WebSearch(directory.root, dispatcher, {
            nameLoads++
            catalogue.associate { it.id to it.displayName }
        }) { error("Saved settings must not start Python") }
        val preferences = local.load().assertSuccess()
        assertEquals("New Paid Engine", preferences.displayNames.getValue("new paid engine"))
        assertEquals("new paid engine", preferences.defaultEngine)
        assertEquals(setOf("new paid engine"), preferences.engines)
        assertEquals(preferences, local.load().assertSuccess())
        assertEquals(1, nameLoads)
        assertFalse(preferences.catalogueLoaded)
        val saved = File(directory.root, "search.json").readText()
        assertFalse(saved.contains("New Paid Engine"))
    }

    @Test fun concurrentCatalogueDemandSharesOneSuccessfulLoad() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var loads = 0
        val cached = WebSearch(directory.root, dispatcher, { catalogue.associate { it.id to it.displayName } }) {
            loads++
            entered.complete(Unit)
            release.await()
            Result.Success(appJson.encodeToJsonElement(catalogue))
        }
        val first = async { cached.loadCatalogue().assertSuccess() }
        entered.await()
        val second = async { cached.loadCatalogue().assertSuccess() }
        release.complete(Unit)
        assertEquals(listOf(catalogue, catalogue), listOf(first, second).awaitAll().map { it.catalogue })
        assertEquals(1, loads)
    }

    @Test fun catalogueFailureCanRetryAndEmptyCatalogueIsCached() = runTest(dispatcher) {
        var loads = 0
        val cached = WebSearch(directory.root, dispatcher, { catalogue.associate { it.id to it.displayName } }) {
            if (++loads == 1) return@WebSearch Result.Failure("Unavailable")
            Result.Success(JsonArray(emptyList()))
        }
        cached.load().assertSuccess()
        assertEquals(0, loads)
        cached.loadCatalogue().assertFailure()
        assertFalse(cached.state.value.catalogueLoaded)
        assertTrue(cached.loadCatalogue().assertSuccess().catalogueLoaded)
        assertTrue(cached.loadCatalogue().assertSuccess().catalogue.isEmpty())
        assertEquals(2, loads)
    }

    @Test fun failedEngineValidationKeepsSuccessfulCatalogueCache() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "", true).assertFailure()
        assertTrue(search.loadCatalogue().assertSuccess().catalogueLoaded)
        assertEquals(1, requests.size)
        assertTrue(search.load().assertSuccess().engines.isEmpty())
    }

    @Test fun searchUsesOnlyDefaultAndItsKeyDespiteSeveralSavedEngines() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "first-key", true).assertSuccess()
        search.saveEngine("optional key engine", "other-key", false).assertSuccess()
        assertEquals(setOf("new paid engine", "optional key engine"), search.load().assertSuccess().engines)
        search.search(query("A search")).assertSuccess()
        val sent = requests.last().getValue("configuration").jsonObject
        assertEquals(listOf("new paid engine"), sent.getValue("engines").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf("new paid engine"), sent.getValue("apiKeys").jsonObject.keys)
        assertEquals("other-key", search.readApiKey("optional key engine").assertSuccess())
    }

    @Test fun editingKeyPreservesOtherKeysAndPublishesOnlyKeyPresence() = runTest(dispatcher) {
        search.saveEngine("new paid engine", "first-key", true).assertSuccess()
        search.saveEngine("optional key engine", "other-key", false).assertSuccess()
        val preferences = search.saveEngine("new paid engine", "replacement-key", false).assertSuccess()
        assertEquals("replacement-key", search.readApiKey("new paid engine").assertSuccess())
        assertEquals("other-key", search.readApiKey("optional key engine").assertSuccess())
        assertEquals(setOf("new paid engine", "optional key engine"), preferences.configuredKeys)
        assertFalse(search.state.value.toString().contains("replacement-key"))
        assertEquals("new paid engine", preferences.defaultEngine)
    }

    @Test fun defaultChangesAndDeletionRemoveKeysAndPersistReplacement() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", false).assertSuccess()
        search.saveEngine("new paid engine", "secret", true).assertSuccess()
        assertEquals("new paid engine", search.load().assertSuccess().defaultEngine)
        search.deleteEngine("new paid engine").assertSuccess()
        assertEquals("new free engine", search.load().assertSuccess().defaultEngine)
        assertEquals("", search.readApiKey("new paid engine").assertSuccess())
        search.deleteEngine("new free engine").assertSuccess()
        assertTrue(search.load().assertSuccess().engines.isEmpty())
        assertNull(search.load().assertSuccess().defaultEngine)
        assertEquals("search_not_configured", search.search(query("A search")).assertFailure().code)
    }

    @Test fun invalidRequiredKeysAndUnknownChoicesDoNotOverwriteSavedValues() = runTest(dispatcher) {
        search.saveEngine("new free engine", "", true).assertSuccess()
        for ((id, key) in listOf("new paid engine" to "", "new paid engine" to "key\nunsafe", "unknown" to "key")) {
            search.saveEngine(id, key, true).assertFailure()
            assertEquals(setOf("new free engine"), search.load().assertSuccess().engines)
        }
        search.saveEngine("optional key engine", "", false).assertSuccess()
        assertFalse("optional key engine" in search.load().assertSuccess().configuredKeys)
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
        assertEquals(setOf("new paid engine"), search.load().assertSuccess().engines)
        assertEquals("saved-key", search.readApiKey("new paid engine").assertSuccess())
        assertNull(search.load().assertSuccess().defaultEngine)
        assertEquals("search_not_configured", search.search(query("A search")).assertFailure().code)
        search.saveEngine("new paid engine", search.readApiKey("new paid engine").assertSuccess(), true).assertSuccess()
        search.search(query("A search")).assertSuccess()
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
        val failing = WebSearch(directory.root, dispatcher, { catalogue.associate { it.id to it.displayName } }) { Result.Failure("private-key") }
        assertFalse(failing.search(query("A search")).assertFailure().message.orEmpty().contains("private-key"))
        val cancelled = WebSearch(directory.root, dispatcher, { catalogue.associate { it.id to it.displayName } }) { throw CancellationException() }
        assertFailsWith<CancellationException> { cancelled.search(query("A search")) }
    }
}
