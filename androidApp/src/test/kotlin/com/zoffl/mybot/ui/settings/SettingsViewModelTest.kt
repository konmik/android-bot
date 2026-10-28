package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderMethod
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import kotlinx.coroutines.awaitCancellation
import com.zoffl.mybot.settings.ProviderLogin
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val saved = BackupConnection("saved.example.com", "22", "user", "password", "/backups")

    private fun actions(
        load: suspend () -> BackupConnection = { saved },
        save: suspend (BackupConnection) -> Unit = {},
        release: () -> Unit = {},
        backup: suspend () -> String = { "backup.tar.gz" },
    ) = SettingsActions({ ProviderCatalog() }, null, null, {}, release,
        ProviderLogin { _, _ -> ProviderCatalog() }, { ProviderCatalog() }, {}, {}, load, save, backup)

    private fun model(scope: CoroutineScope, service: AppStateService, actions: SettingsActions) =
        SettingsViewModel(service).apply { bind(actions, scope); enter(SettingsDestination.Home()) }

    @Test
    fun loadingSurvivesRebindingAndObservesNavigationWithoutScreenCoroutines() = runTest {
        val loaded = CompletableDeferred<BackupConnection>()
        var loads = 0
        val service = AppStateService()
        val model = model(backgroundScope, service, actions(load = { loads++; loaded.await() }))
        model.start()
        runCurrent()
        model.bind(actions(), backgroundScope)
        model.enter(SettingsDestination.Home())
        model.start()
        loaded.complete(saved)
        runCurrent()
        assertEquals(1, loads)
        assertEquals(saved, service.state.value.settings.backup)
        model.navigate(SettingsDestination.Providers())
        runCurrent()
        assertEquals(ProviderCatalog(), service.state.value.settingsCatalog)
        model.leave()
        runCurrent()
        assertNull(service.state.value.settingsCatalog)
    }

    @Test
    fun aConfiguredProviderWithOneMethodStartsAuthentication() = runTest {
        val provider = ModelProvider("native", "Native", true,
            listOf(ProviderMethod("oauth", "Account", "", true)), null)
        val service = AppStateService(AppState(settingsCatalog = ProviderCatalog(providers = listOf(provider))))
        val attempts = mutableListOf<Pair<String, String>>()
        val actions = actions().copy(loginProvider = ProviderLogin { providerId, methodId ->
            attempts.add(providerId to methodId)
            awaitCancellation()
        })
        val model = model(this, service, actions)
        model.loadBackup()
        model.chooseConfiguredProvider("native")
        runCurrent()
        assertEquals(listOf("native" to "oauth"), attempts)
        assertEquals(ProviderRoute.Authentication("native", "oauth", null), model.appState.value.settings.providerRoute)
        model.providerBack()
        runCurrent()
        assertNull(model.appState.value.settings.providerRoute)
    }

    @Test
    fun aConfiguredProviderWithSeveralMethodsShowsTheMethodChoices() = runTest {
        val provider = ModelProvider("native", "Native", true, listOf(
            ProviderMethod("oauth", "Account", "", true),
            ProviderMethod("api_key", "Key", "", false),
        ), null)
        val service = AppStateService(AppState(settingsCatalog = ProviderCatalog(providers = listOf(provider))))
        var attempts = 0
        val model = model(this, service, actions().copy(loginProvider = ProviderLogin { _, _ ->
            attempts++
            ProviderCatalog()
        }))
        model.loadBackup()
        model.chooseConfiguredProvider("native")
        runCurrent()
        assertEquals(0, attempts)
        assertEquals(ProviderRoute.ProviderMethods("native"), model.appState.value.settings.providerRoute)
    }

    @Test
    fun invalidBackupKeepsItsDraftAndNeverReplacesTheSavedDestination() = runTest {
        val service = AppStateService()
        val writes = mutableListOf<BackupConnection>()
        val model = model(this, service, actions(save = writes::add))
        model.loadBackup()
        model.editBackup(saved.copy(host = "bad host"))
        model.saveConnection()
        runCurrent()
        assertTrue(writes.isEmpty())
        assertEquals(saved, model.appState.value.settings.savedBackup)
        assertEquals("bad host", model.appState.value.settings.backup.host)
        assertFalse(model.appState.value.settings.backupError.isNullOrBlank())
        assertTrue(model.appState.value.settings.enabled)
    }

    @Test
    fun savingNormalizesFieldsAndNavigatesOnlyAfterTheWriteSucceeds() = runTest {
        val service = AppStateService()
        val finished = CompletableDeferred<Unit>()
        val writes = mutableListOf<BackupConnection>()
        val model = model(this, service, actions(save = { writes.add(it); finished.await() }))
        model.loadBackup()
        model.navigate(SettingsDestination.BackupConnection())
        model.editBackup(BackupConnection(" new.example.com ", " 2022 ", " user ", " secret ", " /archives "))
        model.saveConnection()
        model.saveConnection()
        runCurrent()
        assertEquals(listOf(BackupConnection("new.example.com", "2022", "user", " secret ", "/archives")), writes)
        assertEquals(SettingsDestination.BackupConnection(), model.appState.value.settings.page)
        assertTrue(service.state.value.settingsSaving)
        finished.complete(Unit)
        runCurrent()
        assertEquals(SettingsDestination.Home(), model.appState.value.settings.page)
        assertEquals("Backup settings saved.", model.appState.value.settings.notice)
        assertFalse(service.state.value.settingsSaving)
    }

    @Test
    fun aFailedSavePreservesTheDraftAndAllowsAnotherSave() = runTest {
        val service = AppStateService()
        var calls = 0
        val model = model(this, service, actions(save = { if (++calls == 1) error("private reason") }))
        model.loadBackup()
        val draft = saved.copy(host = "new.example.com")
        model.editBackup(draft)
        model.saveConnection()
        runCurrent()
        assertEquals(saved, model.appState.value.settings.savedBackup)
        assertEquals(draft, model.appState.value.settings.backup)
        assertEquals("Could not save the backup settings. Try again.", model.appState.value.settings.backupError)
        assertTrue(model.appState.value.settings.enabled)
        model.saveConnection()
        runCurrent()
        assertEquals(draft, model.appState.value.settings.savedBackup)
        assertNull(model.appState.value.settings.backupError)
        assertEquals(2, calls)
    }

    @Test
    fun leavingSettingsReleasesTheWorkerAndReentryLoadsTheCurrentDestination() = runTest {
        val first = AppStateService(AppState(settingsSaving = true))
        var releases = 0
        val model = model(this, first, actions(release = { releases++ }))
        model.loadBackup()
        model.editBackup(saved.copy(host = "discarded.example.com"))
        model.leave()
        assertEquals(1, releases)
        assertFalse(first.state.value.settingsSaving)

        val second = AppStateService()
        val updated = saved.copy(host = "current.example.com")
        val resumed = SettingsViewModel(second)
        resumed.bind(actions(load = { updated }), this)
        resumed.enter(SettingsDestination.BackupConnection())
        resumed.loadBackup()
        assertEquals(updated, resumed.appState.value.settings.backup)
        assertNull(resumed.appState.value.settings.backupError)
        assertFalse(second.state.value.settingsSaving)
    }
    @Test
    fun restoredNavigationKeepsItsPageAndProviderDestination() = runTest {
        val savedState = SavedStateHandle()
        val service = AppStateService()
        val model = SettingsViewModel(service, savedState)
        model.bind(actions(), this)
        model.enter(SettingsDestination.Home())
        model.loadBackup()
        model.navigate(SettingsDestination.Providers())
        model.navigateProvider(ProviderRoute.Selection("oauth"))

        val restored = SettingsViewModel(AppStateService(), savedState)
        restored.bind(actions(), this)
        restored.enter(SettingsDestination.Home())
        assertEquals(SettingsDestination.Providers(), restored.appState.value.settings.page)
        assertEquals(ProviderRoute.Selection("oauth"), restored.appState.value.settings.providerRoute)
        restored.providerBack()
        assertNull(restored.appState.value.settings.providerRoute)
        restored.loadBackup()
        restored.providerBack()
        assertEquals(SettingsDestination.Home(), restored.appState.value.settings.page)
    }

    @Test
    fun processRestorationReturnsToProviderSelectionInsteadOfAnAbandonedLogin() = runTest {
        val savedState = SavedStateHandle()
        val model = SettingsViewModel(AppStateService(), savedState)
        model.bind(actions(), this)
        model.enter(SettingsDestination.Providers())
        val selection = ProviderRoute.Selection("oauth")
        val authentication = ProviderRoute.Authentication("native", "oauth", selection)
        model.navigateProvider(authentication)
        assertEquals(authentication, model.appState.value.settings.providerRoute)

        val restored = SettingsViewModel(AppStateService(), savedState)
        restored.bind(actions(), this)
        restored.enter(SettingsDestination.Home())
        assertEquals(SettingsDestination.Providers(), restored.appState.value.settings.page)
        assertEquals(selection, restored.appState.value.settings.providerRoute)
    }

    @Test
    fun remountingTheSamePageKeepsItsBackupDraft() = runTest {
        var loads = 0
        val service = AppStateService()
        val model = model(this, service, actions(load = { loads++; saved }))
        model.loadBackup()
        model.navigate(SettingsDestination.BackupConnection())
        model.pageChanged(SettingsDestination.BackupConnection())
        val draft = saved.copy(host = "draft.example.com")
        model.editBackup(draft)

        model.enter(SettingsDestination.Home())
        model.loadBackup()
        model.pageChanged(SettingsDestination.BackupConnection())
        assertEquals(draft, model.appState.value.settings.backup)
        assertEquals(1, loads)
    }

}
