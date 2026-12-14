package com.zoffl.mybot.ui.settings

import io.mockk.every


import com.zoffl.mybot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.mockk

import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.fixtures.fixtureAdb
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.search.StoredWebSearch
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingPermission
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupUiState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineDialog
import com.zoffl.mybot.ui.settings.searchengine.hasChanges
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
        val engines = listOf(SearchEngine("keyed", "Keyed", true, true))
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.newFolder() }, StandardTestDispatcher(testScheduler)),
            fixtureSearchCatalogue(engines))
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
        val engines = listOf(SearchEngine("first", "First", false, false), SearchEngine("second", "Second", false, false))
        val search = StoredWebSearch(SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.newFolder() }, StandardTestDispatcher(testScheduler)),
            fixtureSearchCatalogue(engines))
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
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.Notifications)))
        val permissions = mockPermissions(permissionsState)
        var starts = 0
        val launcher = mockk<AdbPairingLauncher> { every { start() } answers { starts++ } }
        val model = fixtureAdb(saved, device, setup, pairing, permissions = permissions, pairingLauncher = launcher)
        store.put("adb", model)
        assertEquals(AdbSetupUiState(timeoutDisabled = true), model.state.value)
        model.requestPairing()
        runCurrent()
        assertEquals(0, starts)
        val notice = "Allow notifications to enter the pairing code while Settings is open."
        assertEquals(notice, model.state.value.status)
        assertEquals(AdbPairingPermission.Notifications, model.state.value.missingPermission)
        assertEquals(AdbSetupStatusKind.Error, model.state.value.kind)
        val restored = fixtureAdb(saved, device, setup, pairing, permissions = permissions, pairingLauncher = launcher)
        store.put("restored-adb", restored)
        assertEquals(notice, restored.state.value.status)
        assertEquals(AdbPairingPermission.Notifications, restored.state.value.missingPermission)
        pairing.value = PairingStatus("Ready for the pairing code", kind = AdbSetupStatusKind.Progress)
        runCurrent()
        assertEquals(notice, model.state.value.status)
        permissionsState.value = AppPermissionState(emptyList())
        model.requestPairing()
        runCurrent()
        assertEquals(1, starts)
        assertNull(model.state.value.missingPermission)
        assertEquals("Ready for the pairing code", model.state.value.status)
        assertEquals(AdbSetupStatusKind.Progress, model.state.value.kind)
    }
}
