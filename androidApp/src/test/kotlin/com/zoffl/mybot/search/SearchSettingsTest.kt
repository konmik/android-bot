package com.zoffl.mybot.search

import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchSettingsTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun selectedKeysPersistIndependentlyAndNeverEnterPublicState() = runTest {
        val settings = SearchSettings(directory.root)
        assertEquals(setOf("duckduckgo", "brave"), settings.load().engines)
        val preferences = settings.save(setOf("braveapi"), mapOf("braveapi" to "first-key"))
        assertEquals(setOf("braveapi"), preferences.configuredKeys)
        assertFalse(preferences.toString().contains("first-key"))
        val reopened = SearchSettings(directory.root)
        assertEquals("first-key", reopened.readConfiguration().apiKeys["braveapi"])
        reopened.save(setOf("braveapi"), emptyMap())
        assertEquals("first-key", reopened.readConfiguration().apiKeys["braveapi"])
        reopened.save(setOf("duckduckgo"), mapOf("braveapi" to ""))
        assertTrue(reopened.readConfiguration().apiKeys.isEmpty())
        assertFalse(Files.exists(directory.root.resolve("search.json.tmp").toPath()))
    }

    @Test fun invalidSelectionDoesNotOverwriteSavedSettings() = runTest {
        val settings = SearchSettings(directory.root)
        settings.save(setOf("brave"), emptyMap())
        for (engines in listOf(emptySet(), setOf("unknown"), setOf("braveapi"))) {
            assertFailsWith<IllegalArgumentException> { settings.save(engines, emptyMap()) }
            assertEquals(setOf("brave"), settings.readConfiguration().engines)
        }
        assertFailsWith<IllegalArgumentException> { settings.save(setOf("brave"), mapOf("braveapi" to "key\nunsafe")) }
        assertEquals(setOf("brave"), settings.readConfiguration().engines)
    }

    @Test fun queryLimitCountsUnicodeCharacters() {
        validateSearchQuery("\uD83D\uDE00".repeat(128))
        for (query in listOf("", "  ", "\uD83D\uDE00".repeat(129))) {
            assertFailsWith<IllegalArgumentException> { validateSearchQuery(query) }
        }
    }
}
