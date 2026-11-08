package com.zoffl.mybot.search

import kotlinx.serialization.json.JsonElement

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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    @Test fun searchObservesAnExternallyRemovedDefaultAndRecoversWhenItIsRestored() = runTest(dispatcher) {
        val file = File(directory.root, "search.json")
        val saved = """{"engines":["free"],"defaultEngine":"free"}"""
        file.writeText(saved)
        val requests = mutableListOf<JsonObject>()
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { emptyMap() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); requests += it
            Result.Success(JsonArray(emptyList())) } })
        search.load().assertSuccess()
        file.writeText("""{"engines":["free"]}""")
        val query = buildJsonObject { put("query", "Example") }
        assertEquals("search_not_configured", search.search(query).assertFailure().code)
        assertEquals(emptyList(), requests)
        file.writeText(saved)
        search.search(query).assertSuccess()
        assertEquals(1, requests.size)
        assertEquals("free", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
    }

    @Test fun missingAndStructuredQueriesFailBeforeSettingsOrNetworkAccess() = runTest(dispatcher) {
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, dispatcher,
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { error("Invalid queries must not load settings") } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val it = firstArg<JsonObject>(); error("Invalid queries must not reach the network") } })
        for (input in listOf(
            JsonObject(emptyMap()),
            buildJsonObject { put("query", JsonNull) },
            buildJsonObject { put("query", JsonObject(emptyMap())) },
            buildJsonObject { put("query", JsonArray(emptyList())) },
        )) {
            assertEquals("invalid_arguments", search.search(input).assertFailure().code)
        }
        assertEquals(Readiness.Loading, search.state.value)
        assertFalse(File(directory.root, "search.json").exists())
    }
}
