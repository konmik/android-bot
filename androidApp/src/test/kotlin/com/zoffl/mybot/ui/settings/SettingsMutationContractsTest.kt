package com.zoffl.mybot.ui.settings

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureAdb
import com.zoffl.mybot.fixtures.fixtureSearchCatalogue
import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ref
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.permissions.AppPermission
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingPermission
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupUiState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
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
    fun anInvalidKeyFailsAndCanBeCorrectedAndSaved() = test { store ->
        val engines = listOf(SearchEngine("keyed", "Keyed", true, true))
        val search = StoredWebSearch(
            SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.newFolder() }, StandardTestDispatcher(testScheduler)),
            fixtureSearchCatalogue(engines),
        )
        val model = fixtureSearchEngine(search, "keyed", true)
        store.put("editor", model)
        runCurrent()
        assertEquals("Invalid search API key.", model.save("invalid\nkey", true).assertFailure())
        assertEquals("", search.readApiKey("keyed").assertSuccess())
        model.save("corrected-key", true).assertSuccess()
        assertEquals("corrected-key", search.readApiKey("keyed").assertSuccess())
    }

    @Test
    fun aFailedDefaultModelSaveCanBeRetriedWithoutDiscardingTheCatalogue() = test { store ->
        val old = AvailableModel("provider", "old", "Old")
        val choice = AvailableModel("provider", "new", "New")
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("provider", "Provider", true, emptyList(), null)),
            models = listOf(old, choice),
            defaultModel = old.ref,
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
        val observing = launch { model.observeModels() }
        runCurrent()
        assertEquals("Could not save the default model", model.select(choice.ref).assertFailure())
        assertEquals(old.ref, model.state.value.catalog?.defaultModel)
        model.select(choice.ref).assertSuccess()
        runCurrent()
        assertEquals(2, saves)
        assertNull(model.state.value.error)
        assertEquals(choice.ref, model.state.value.catalog?.defaultModel)
        observing.cancel()
    }

    @Test
    fun cancellingModelSelectionCancelsItsSaveWithoutStartingAnotherQuery() = test { store ->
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
        val observing = launch { model.observeModels() }
        runCurrent()
        val saving = async { model.select(choice.ref) }
        runCurrent()
        val queries = session.queries.toList()
        val visible = model.state.value.catalog
        saving.cancel()
        observing.cancel()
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
