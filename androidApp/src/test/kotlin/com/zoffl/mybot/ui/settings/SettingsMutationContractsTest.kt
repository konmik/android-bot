package com.zoffl.mybot.ui.settings

import io.mockk.every

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.mockk.mockk
import io.mockk.coEvery

import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.fixtures.fixtureAdb
import com.zoffl.mybot.stateful.search.StoredWebSearch
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupUiState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.SearchEnginePhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsMutationContractsTest {
    @get:Rule val directory = TemporaryFolder()

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try { action(store) } finally { store.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test
    fun anInvalidKeyStaysEditableAndCanBeCorrectedWithoutLosingTheEditor() = test { store ->
        val engines = listOf(SearchEngine("keyed", "Keyed", false, true, true))
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.newFolder() }, StandardTestDispatcher(testScheduler),
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(engines))
        }
            }; request(firstArg<JsonObject>()) } })
        val model = fixtureSearchEngine(search, "keyed", true)
        store.put("editor", model)
        runCurrent()
        model.editKey("invalid\nkey")
        model.save()
        runCurrent()
        assertEquals(SearchEnginePhase.Editing, model.state.value.phase)
        assertEquals("Invalid search API key.", model.state.value.message)
        assertEquals("invalid\nkey", model.state.value.apiKey)
        assertEquals("", search.readApiKey("keyed").assertSuccess())
        model.editKey("corrected-key")
        model.save()
        runCurrent()
        assertEquals(SearchEnginePhase.Completed, model.state.value.phase)
        assertNull(model.state.value.message)
        assertEquals("", model.state.value.apiKey)
        assertEquals("corrected-key", search.readApiKey("keyed").assertSuccess())
    }

    @Test
    fun changingOnlyTheDefaultNeedsDiscardConfirmationAndDoesNotWriteBeforeSave() = test { store ->
        val engines = listOf(SearchEngine("first", "First", true, false, false), SearchEngine("second", "Second", false, false, false))
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.newFolder() }, StandardTestDispatcher(testScheduler),
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { emptyMap() }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            Result.Success(appJson.encodeToJsonElement(engines))
        }
            }; request(firstArg<JsonObject>()) } })
        search.saveEngine("first", "", true).assertSuccess()
        search.saveEngine("second", "", false).assertSuccess()
        val model = fixtureSearchEngine(search, "second", false)
        store.put("editor", model)
        runCurrent()
        var back = 0
        model.selectDefault(true)
        model.requestBack { back++ }
        runCurrent()
        assertEquals(SearchEngineDialog.Discard, model.state.value.dialog)
        assertEquals(0, back)
        model.dismissDialog()
        runCurrent()
        assertTrue(model.state.value.useAsDefault)
        assertEquals("first", model.state.value.defaultEngine)
        model.selectDefault(false)
        model.requestBack { back++ }
        runCurrent()
        assertEquals(1, back)
        assertEquals(SearchEngineDialog.None, model.state.value.dialog)
        assertEquals("first", model.state.value.defaultEngine)
        assertFalse(model.state.value.hasChanges)
    }

    @Test
    fun aFailedDefaultModelSaveCanBeRetriedWithoutDiscardingTheCatalogue() = test { store ->
        val old = AvailableModel("provider", "old", "Old")
        val choice = AvailableModel("provider", "new", "New")
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("provider", "Provider", true, emptyList(), null)),
            models = listOf(old, choice), defaultModel = old.ref,
        )
        var saves = 0
        val session = ProviderScenario().apply {
            state.value = providerFixtureState(catalog)
            saveAction = { model ->
                if (++saves == 1) Result.Failure("Could not save the default model")
                else Result.Success(catalog.copy(defaultModel = model))
            }
        }
        val model = DefaultModelViewModel(session.mock)
        store.put("picker", model)
        model.resume()
        runCurrent()
        model.select(choice.ref)
        runCurrent()
        assertFalse(model.state.value.saving)
        assertEquals("Could not save the default model", model.state.value.error)
        assertEquals(old.ref, model.state.value.catalog?.defaultModel)
        model.select(choice.ref)
        runCurrent()
        assertEquals(2, saves)
        assertFalse(model.state.value.saving)
        assertNull(model.state.value.error)
        assertEquals(choice.ref, model.state.value.catalog?.defaultModel)
    }

    @Test
    fun leavingTheModelPickerCancelsItsSaveWithoutStartingAnotherQuery() = test { store ->
        val choice = AvailableModel("provider", "new", "New")
        val catalog = ProviderCatalog(models = listOf(choice))
        val cancelled = CompletableDeferred<Unit>()
        val session = ProviderScenario().apply {
            state.value = providerFixtureState(catalog)
            saveAction = {
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
        }
        val model = DefaultModelViewModel(session.mock)
        store.put("picker", model)
        model.resume()
        runCurrent()
        model.select(choice.ref)
        runCurrent()
        assertTrue(model.state.value.saving)
        val queries = session.queries.toList()
        val visible = model.state.value.catalog
        store.clear()
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertNull(model.state.value.error)
        assertEquals(queries, session.queries)
        assertEquals(visible, model.state.value.catalog)
        assertEquals(listOf(choice), model.state.value.catalog?.models)
    }

    @Test
    fun disabledNotificationsBlockPairingUntilTheUserRetriesWithThemEnabled() = test { store ->
        val saved = SavedStateHandle()
        val device = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val setup = MutableStateFlow(AdbSetupState())
        val pairing = MutableStateFlow(PairingStatus(""))
        val model = fixtureAdb(saved, device, setup, pairing)
        store.put("adb", model)
        assertEquals(AdbSetupUiState(), model.state.value)
        assertEquals(listOf("android.permission.POST_NOTIFICATIONS"), model.requiredPermissions(false, true))
        assertEquals(listOf("android.permission.POST_NOTIFICATIONS", "android.permission.ACCESS_LOCAL_NETWORK"), model.requiredPermissions(false, false))
        var notifications = false
        var starts = 0
        model.bind(AdbSetupActions({ emptyList() }, { error("No runtime permissions are missing") }, { notifications }, { starts++ }))
        model.requestPairing()
        runCurrent()
        assertEquals(0, starts)
        val notice = "Allow notifications to enter the pairing code while Settings is open."
        assertEquals(notice, model.state.value.status)
        assertEquals(notice, saved.get<String>("notice"))
        assertEquals(AdbSetupStatusKind.Error, model.state.value.kind)
        pairing.value = PairingStatus("Ready for the pairing code", kind = AdbSetupStatusKind.Progress)
        runCurrent()
        assertEquals(notice, model.state.value.status)
        notifications = true
        model.requestPairing()
        runCurrent()
        assertEquals(1, starts)
        assertEquals("", model.state.value.notice)
        assertEquals("Ready for the pairing code", model.state.value.status)
        assertEquals(AdbSetupStatusKind.Progress, model.state.value.kind)
    }
}
