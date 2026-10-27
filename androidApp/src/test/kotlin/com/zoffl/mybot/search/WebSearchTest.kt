package com.zoffl.mybot.search

import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.serialization.appJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebSearchTest {
    @get:Rule val directory = TemporaryFolder()
    private val catalogue = listOf(
        SearchEngine("new free engine", true, false, false),
        SearchEngine("new paid engine", false, true, true),
        SearchEngine("optional key engine", false, true, false),
    )
    private val requests = mutableListOf<JsonObject>()
    private val search get() = WebSearch(directory.root) { input ->
        requests += input
        if (input["operation"]?.jsonPrimitive?.content == "catalogue") appJson.encodeToJsonElement(catalogue) else JsonArray(emptyList())
    }
    private fun query(text: String) = buildJsonObject { put("query", text) }

    @Test fun nativeCatalogueSuppliesChoicesDefaultsAndKeyRequirements() = runTest {
        val preferences = search.load()
        assertEquals(catalogue, preferences.catalogue)
        assertEquals(setOf("new free engine"), preferences.engines)
        assertFailsWith<IllegalArgumentException> { search.save(setOf("new paid engine"), emptyMap()) }
        search.save(setOf("optional key engine"), emptyMap())
        assertEquals(setOf("optional key engine"), search.load().engines)
    }

    @Test fun savedKeysStayPrivateAndAreRetainedOrRemovedExplicitly() = runTest {
        val preferences = search.save(setOf("new paid engine"), mapOf("new paid engine" to "first-key"))
        assertEquals(setOf("new paid engine"), preferences.configuredKeys)
        assertFalse(preferences.toString().contains("first-key"))
        search.save(setOf("new paid engine"), emptyMap())
        search.search(query("A search"))
        assertEquals("first-key", requests.last().getValue("configuration").jsonObject.getValue("apiKeys").jsonObject.getValue("new paid engine").jsonPrimitive.content)
        search.save(setOf("new free engine"), mapOf("new paid engine" to ""))
        search.search(query("A search"))
        assertTrue(requests.last().getValue("configuration").jsonObject.getValue("apiKeys").jsonObject.isEmpty())
    }

    @Test fun invalidChoicesDoNotOverwriteSavedChoices() = runTest {
        search.save(setOf("new free engine"), emptyMap())
        for (engines in listOf(emptySet(), setOf("unknown"), setOf("new paid engine"))) {
            assertFailsWith<IllegalArgumentException> { search.save(engines, emptyMap()) }
            assertEquals(setOf("new free engine"), search.load().engines)
        }
        assertFailsWith<IllegalArgumentException> { search.save(setOf("new free engine"), mapOf("unknown" to "key")) }
        assertFailsWith<IllegalArgumentException> { search.save(setOf("new free engine"), mapOf("new paid engine" to "key\nunsafe")) }
        assertEquals(setOf("new free engine"), search.load().engines)
    }

    @Test fun queriesAreValidatedAtTheAppBoundaryAndNativeDefaultsRemainUnset() = runTest {
        search.search(query("\uD83D\uDE00".repeat(128)))
        assertEquals(JsonNull, requests.last().getValue("configuration").jsonObject["engines"])
        val before = requests.size
        for (text in listOf("", "  ", "\uD83D\uDE00".repeat(129))) {
            assertEquals("invalid_arguments", assertFailsWith<DeviceFailure> { search.search(query(text)) }.code)
        }
        assertEquals(before, requests.size)
        assertFailsWith<DeviceFailure> { search.search(buildJsonObject { put("query", 7) }) }
    }

    @Test fun failuresConcealDetailsAndCancellationPropagates() = runTest {
        val failing = WebSearch(directory.root) { throw IllegalStateException("private-key") }
        assertFalse(assertFailsWith<DeviceFailure> { failing.search(query("A search")) }.message.orEmpty().contains("private-key"))
        val cancelled = WebSearch(directory.root) { throw CancellationException() }
        assertFailsWith<CancellationException> { cancelled.search(query("A search")) }
    }
}
