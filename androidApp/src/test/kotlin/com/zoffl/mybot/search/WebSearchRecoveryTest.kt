package com.zoffl.mybot.search

import io.mockk.coEvery

import io.mockk.every

import io.mockk.mockk

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.util.appJson
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertIs
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSetupState

class WebSearchRecoveryTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val directory = TemporaryFolder()
    private val engines = listOf(SearchEngine("free", "Free", true, false, false))

    @Test fun failedCataloguePreventsDeletionAndLeavesSavedSettingsUntouched() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        val saved = """{"engines":["free"],"defaultEngine":"free"}"""
        file.writeText(saved)
        var unavailable = true
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { mapOf("free" to "Free") } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); if (unavailable) Result.Failure("Catalogue offline")
            else Result.Success(appJson.encodeToJsonElement(engines)) } })
        assertEquals("Catalogue offline", search.deleteEngine("free").assertFailure())
        assertEquals(saved, file.readText())
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
        unavailable = false
        search.deleteEngine("free").assertSuccess()
        val preferences = assertIs<Readiness.Partial<SearchSetupState>>(search.state.value).state.settings
        assertEquals(emptySet(), preferences?.engines)
        val reloaded = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { emptyMap() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); error("Loading settings must not request the catalogue") } })
        reloaded.load().assertSuccess()
        assertEquals(emptySet(), assertIs<Readiness.Partial<SearchSetupState>>(reloaded.state.value).state.settings?.engines)
    }

    @Test fun agentConfigurationObservesAnExternallyRemovedDefaultAndRecoversWhenItIsRestored() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        val saved = """{"engines":["free"],"defaultEngine":"free"}"""
        file.writeText(saved)
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { emptyMap() } },
            mockk<SearchProcess>())
        search.load().assertSuccess()
        file.writeText("""{"engines":["free"]}""")
        assertEquals("search_not_configured", search.defaultEngineConfiguration().assertFailure().code)
        file.writeText(saved)
        assertEquals("free", search.defaultEngineConfiguration().assertSuccess().getValue("engine").jsonPrimitive.content)
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
    }
}
