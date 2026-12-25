package com.zoffl.android.bot.search

import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every

import io.mockk.mockk
import io.mockk.verify

import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue
import com.zoffl.android.bot.gateway.search.SearchEngineCatalogue
import com.zoffl.android.bot.gateway.search.SearchSettingsStore

import android.app.Application
import android.content.res.AssetManager

import com.zoffl.android.bot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertIs
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.stateful.search.SearchPreferences

class WebSearchRecoveryTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val engines = listOf(SearchEngine("free", "Free", false, false))

    @Test fun savedSearchWorksWithoutOpeningTheBundledCatalogue() = runTest(dispatcher) {
        val bundledAssets = mockk<AssetManager> {
            every { open("search-providers.json") } returns """["unknown-provider"]""".byteInputStream()
        }
        val app = mockk<Application> {
            every { assets } returns bundledAssets
            every { noBackupFilesDir } returns directory.root
            every { getString(R.string.search_catalogue_error_load) } returns "Could not load search engines."
            every { getString(R.string.search_settings_error_load) } returns "Could not load search settings."
            every { getString(R.string.search_settings_error_save) } returns "Could not save search engine settings."
        }
        val catalogue = SearchEngineCatalogue(app, mockDispatchers(dispatcher))
        val search = StoredWebSearch(SearchSettingsStore(app, mockDispatchers(dispatcher)), catalogue, mockDispatchers())
        search.saveEngine("braveapi", "saved-key", true).assertSuccess()
        val reopened = StoredWebSearch(SearchSettingsStore(app, mockDispatchers(dispatcher)), catalogue, mockDispatchers())
        val result = reopened.readDefaultEngine().assertSuccess()

        assertEquals("braveapi", result.id)
        assertEquals("saved-key", result.apiKey)
        verify(exactly = 0) { bundledAssets.open(any<String>()) }
        catalogue.load().assertFailure()
    }

    @Test fun agentConfigurationObservesAnExternallyRemovedDefaultAndRecoversWhenItIsRestored() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        val saved = """{"engines":["free"],"defaultEngine":"free"}"""
        file.writeText(saved)
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.root }, mockDispatchers(dispatcher)),
            fixtureSearchCatalogue(engines), mockDispatchers())
        search.load().assertSuccess()
        file.writeText("""{"engines":["free"]}""")
        assertEquals(DefaultSearchEngineFailure.DefaultUnavailable, search.readDefaultEngine().assertFailure())
        file.writeText(saved)
        assertEquals("free", search.readDefaultEngine().assertSuccess().id)
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
    }
}
