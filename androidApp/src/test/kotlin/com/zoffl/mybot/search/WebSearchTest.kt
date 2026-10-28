package com.zoffl.mybot.search

import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.AppStateService
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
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
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(
        SearchEngine("new free engine", "New Free Engine", true, false, false),
        SearchEngine("new paid engine", "New Paid Engine", false, true, true),
        SearchEngine("optional key engine", "Optional Key Engine", false, true, false),
    )
    private val requests = mutableListOf<JsonObject>()
    private val service = AppStateService()
    private val search by lazy { WebSearch(directory.root, service, { catalogue.associate { it.id to it.displayName } }) { input ->
        requests += input
        if (input["operation"]?.jsonPrimitive?.content == "catalogue") appJson.encodeToJsonElement(catalogue) else JsonArray(emptyList())
    } }
    private fun query(text: String) = buildJsonObject { put("query", text) }

    @Test fun savedSettingsLoadWithoutCatalogueAndDemandedCatalogueIsCached() = runTest {
        val preferences = search.load()
        assertTrue(preferences.loaded)
        assertTrue(preferences.catalogue.isEmpty())
        assertFalse(preferences.catalogueLoaded)
        assertTrue(preferences.engines.isEmpty())
        assertNull(preferences.defaultEngine)
        search.load()
        assertTrue(requests.isEmpty())
        assertEquals(catalogue, search.loadCatalogue().catalogue)
        assertTrue(search.loadCatalogue().catalogueLoaded)
        search.load()
        search.saveEngine("new free engine", "", false)
        assertEquals(1, requests.count { it["operation"]?.jsonPrimitive?.content == "catalogue" })
        assertEquals("new free engine", service.state.value.searchSettings.defaultEngine)
    }

    @Test fun savedIdsUseCachedDisplayNamesWithoutStartingCatalogue() = runTest {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"},"defaultEngine":"new paid engine"}""")
        var nameLoads = 0
        val local = WebSearch(directory.root, service, {
            nameLoads++
            catalogue.associate { it.id to it.displayName }
        }) { error("Saved settings must not start Python") }
        val preferences = local.load()
        assertEquals("New Paid Engine", preferences.displayNames.getValue("new paid engine"))
        assertEquals("new paid engine", preferences.defaultEngine)
        assertEquals(setOf("new paid engine"), preferences.engines)
        assertEquals(preferences, local.load())
        assertEquals(1, nameLoads)
        assertFalse(preferences.catalogueLoaded)
        val saved = File(directory.root, "search.json").readText()
        assertFalse(saved.contains("New Paid Engine"))
    }

    @Test fun concurrentCatalogueDemandSharesOneSuccessfulLoad() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var loads = 0
        val cached = WebSearch(directory.root, service, { catalogue.associate { it.id to it.displayName } }) {
            loads++
            entered.complete(Unit)
            release.await()
            appJson.encodeToJsonElement(catalogue)
        }
        val first = async { cached.loadCatalogue() }
        entered.await()
        val second = async { cached.loadCatalogue() }
        release.complete(Unit)
        assertEquals(listOf(catalogue, catalogue), listOf(first, second).awaitAll().map { it.catalogue })
        assertEquals(1, loads)
    }

    @Test fun catalogueFailureCanRetryAndEmptyCatalogueIsCached() = runTest {
        var loads = 0
        val cached = WebSearch(directory.root, service, { catalogue.associate { it.id to it.displayName } }) {
            if (++loads == 1) throw IllegalStateException("Unavailable")
            JsonArray(emptyList())
        }
        cached.load()
        assertEquals(0, loads)
        assertFailsWith<IllegalStateException> { cached.loadCatalogue() }
        assertFalse(service.state.value.searchSettings.catalogueLoaded)
        assertTrue(cached.loadCatalogue().catalogueLoaded)
        assertTrue(cached.loadCatalogue().catalogue.isEmpty())
        assertEquals(2, loads)
    }

    @Test fun failedEngineValidationKeepsSuccessfulCatalogueCache() = runTest {
        assertFailsWith<IllegalArgumentException> { search.saveEngine("new paid engine", "", true) }
        assertTrue(search.loadCatalogue().catalogueLoaded)
        assertEquals(1, requests.size)
        assertTrue(search.load().engines.isEmpty())
    }

    @Test fun searchUsesOnlyDefaultAndItsKeyDespiteSeveralSavedEngines() = runTest {
        search.saveEngine("new paid engine", "first-key", true)
        search.saveEngine("optional key engine", "other-key", false)
        assertEquals(setOf("new paid engine", "optional key engine"), search.load().engines)
        search.search(query("A search"))
        val sent = requests.last().getValue("configuration").jsonObject
        assertEquals(listOf("new paid engine"), sent.getValue("engines").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf("new paid engine"), sent.getValue("apiKeys").jsonObject.keys)
        assertEquals("other-key", search.readApiKey("optional key engine"))
    }

    @Test fun editingKeyPreservesOtherKeysAndPublishesOnlyKeyPresence() = runTest {
        search.saveEngine("new paid engine", "first-key", true)
        search.saveEngine("optional key engine", "other-key", false)
        val preferences = search.saveEngine("new paid engine", "replacement-key", false)
        assertEquals("replacement-key", search.readApiKey("new paid engine"))
        assertEquals("other-key", search.readApiKey("optional key engine"))
        assertEquals(setOf("new paid engine", "optional key engine"), preferences.configuredKeys)
        assertFalse(service.state.value.toString().contains("replacement-key"))
        assertEquals("new paid engine", preferences.defaultEngine)
    }

    @Test fun defaultChangesAndDeletionRemoveKeysAndPersistReplacement() = runTest {
        search.saveEngine("new free engine", "", false)
        search.saveEngine("new paid engine", "secret", true)
        assertEquals("new paid engine", search.load().defaultEngine)
        search.deleteEngine("new paid engine")
        assertEquals("new free engine", search.load().defaultEngine)
        assertEquals("", search.readApiKey("new paid engine"))
        search.deleteEngine("new free engine")
        assertTrue(search.load().engines.isEmpty())
        assertNull(search.load().defaultEngine)
        assertEquals("search_not_configured", assertFailsWith<DeviceFailure> { search.search(query("A search")) }.code)
    }

    @Test fun invalidRequiredKeysAndUnknownChoicesDoNotOverwriteSavedValues() = runTest {
        search.saveEngine("new free engine", "", true)
        for ((id, key) in listOf("new paid engine" to "", "new paid engine" to "key\nunsafe", "unknown" to "key")) {
            assertFailsWith<IllegalArgumentException> { search.saveEngine(id, key, true) }
            assertEquals(setOf("new free engine"), search.load().engines)
        }
        search.saveEngine("optional key engine", "", false)
        assertFalse("optional key engine" in search.load().configuredKeys)
        search.saveEngine("optional key engine", "optional-secret", false)
        search.saveEngine("optional key engine", "", false)
        assertEquals("", search.readApiKey("optional key engine"))
    }

    @Test fun failedWriteKeepsSavedKeyDefaultAndPublishedState() = runTest {
        search.saveEngine("new paid engine", "saved-key", true)
        val before = service.state.value.searchSettings
        File(directory.root, "search.json.tmp").mkdir()
        assertFailsWith<Exception> { search.saveEngine("new paid engine", "replacement-key", true) }
        assertEquals("saved-key", search.readApiKey("new paid engine"))
        assertEquals(before, service.state.value.searchSettings)
    }

    @Test fun savedConfigurationWithoutNewDefaultRetainsKeysAndRequiresSelection() = runTest {
        File(directory.root, "search.json").writeText("""{"engines":["new paid engine"],"apiKeys":{"new paid engine":"saved-key"}}""")
        assertEquals(setOf("new paid engine"), search.load().engines)
        assertEquals("saved-key", search.readApiKey("new paid engine"))
        assertNull(search.load().defaultEngine)
        assertEquals("search_not_configured", assertFailsWith<DeviceFailure> { search.search(query("A search")) }.code)
        search.saveEngine("new paid engine", search.readApiKey("new paid engine"), true)
        search.search(query("A search"))
    }

    @Test fun queriesAreValidatedBeforeRequestsAndSupportUnicode() = runTest {
        search.saveEngine("new free engine", "", true)
        search.search(query("\uD83D\uDE00".repeat(128)))
        val before = requests.size
        for (text in listOf("", "  ", "\uD83D\uDE00".repeat(129))) {
            assertEquals("invalid_arguments", assertFailsWith<DeviceFailure> { search.search(query(text)) }.code)
        }
        assertEquals(before, requests.size)
        assertFailsWith<DeviceFailure> { search.search(buildJsonObject { put("query", 7) }) }
    }

    @Test fun failuresConcealDetailsAndCancellationPropagates() = runTest {
        search.saveEngine("new free engine", "", true)
        val failing = WebSearch(directory.root, AppStateService(), { catalogue.associate { it.id to it.displayName } }) { throw IllegalStateException("private-key") }
        assertFalse(assertFailsWith<DeviceFailure> { failing.search(query("A search")) }.message.orEmpty().contains("private-key"))
        val cancelled = WebSearch(directory.root, AppStateService(), { catalogue.associate { it.id to it.displayName } }) { throw CancellationException() }
        assertFailsWith<CancellationException> { cancelled.search(query("A search")) }
    }
}
