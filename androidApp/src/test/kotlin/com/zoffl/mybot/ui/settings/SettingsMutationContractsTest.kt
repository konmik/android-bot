package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureAdb
import com.zoffl.mybot.fixtures.fixtureSearchCatalogue
import com.zoffl.mybot.fixtures.fixtureSearchEngine
import com.zoffl.mybot.fixtures.mockPermissions
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.ui.settings.adbsetup.AdbPairingPermission
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupUiState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelUiState
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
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
            SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns directory.newFolder() }, mockDispatchers(StandardTestDispatcher(testScheduler))),
            fixtureSearchCatalogue(engines),
        mockDispatchers(),
        )
        val model = fixtureSearchEngine(search, "keyed", true)
        store.put("editor", model)
        runCurrent()
        assertEquals(UiText.Resource(R.string.search_validation_invalid_key), model.save("invalid\nkey", true).assertFailure())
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
            defaultModel = modelRefOf(old),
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
        assertEquals("Could not save the default model", model.select(modelRefOf(choice)).assertFailure())
        assertEquals(modelRefOf(old), assertIs<DefaultModelUiState.Loaded>(model.state.value).catalog.defaultModel)
        model.select(modelRefOf(choice)).assertSuccess()
        runCurrent()
        assertEquals(2, saves)
        val loaded = assertIs<DefaultModelUiState.Loaded>(model.state.value)
        assertNull(loaded.error)
        assertEquals(modelRefOf(choice), loaded.catalog.defaultModel)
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
        runCurrent()
        val saving = async { model.select(modelRefOf(choice)) }
        runCurrent()
        val queries = session.queries.toList()
        val visible = assertIs<DefaultModelUiState.Loaded>(model.state.value).catalog
        saving.cancel()
        runCurrent()
        assertTrue(cancelled.isCompleted)
        val loaded = assertIs<DefaultModelUiState.Loaded>(model.state.value)
        assertNull(loaded.error)
        assertEquals(queries, session.queries)
        assertEquals(visible, loaded.catalog)
        assertEquals(listOf(choice), loaded.catalog.models)
    }

    @Test
    fun disabledNotificationsBlockPairingUntilTheUserRetriesWithThemEnabled() = test { store ->
        val device = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val setup = MutableStateFlow(AdbSetupState())
        val pairing = MutableStateFlow<PairingStatus>(PairingStatus.Ready())
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.Notifications)))
        val permissions = mockPermissions(permissionsState)
        var starts = 0
        val launcher = mockk<AdbPairingLauncher> { every { start() } answers { starts++ } }
        val model = fixtureAdb(device, setup, pairing, permissions = permissions, pairingLauncher = launcher)
        store.put("adb", model)
        assertEquals(AdbSetupUiState.Disconnected(null, AdbSetupStatusKind.Info, timeoutDisabled = true, missingPermission = AdbPairingPermission.Notifications), model.state.value)
        assertEquals(AdbPairingPermission.Notifications, model.requestPairing().assertFailure())
        runCurrent()
        assertEquals(0, starts)
        assertEquals(R.string.adb_setup_permission_notifications, assertIs<AdbSetupUiState.Disconnected>(model.state.value).missingPermission?.messageRes)
        val restored = fixtureAdb(device, setup, pairing, permissions = permissions, pairingLauncher = launcher)
        store.put("restored-adb", restored)
        assertEquals(AdbPairingPermission.Notifications, assertIs<AdbSetupUiState.Disconnected>(restored.state.value).missingPermission)
        pairing.value = PairingStatus.Ready(R.string.adb_pairing_status_enter_code, kind = AdbSetupStatusKind.Progress)
        runCurrent()
        assertEquals(AdbPairingPermission.Notifications, assertIs<AdbSetupUiState.Disconnected>(model.state.value).missingPermission)
        permissionsState.value = AppPermissionState(emptyList())
        model.requestPairing().assertSuccess()
        runCurrent()
        assertEquals(1, starts)
        val ready = assertIs<AdbSetupUiState.Disconnected>(model.state.value)
        assertNull(ready.missingPermission)
        assertEquals(R.string.adb_pairing_status_enter_code, ready.statusRes)
        assertEquals(AdbSetupStatusKind.Progress, ready.kind)
    }
}
