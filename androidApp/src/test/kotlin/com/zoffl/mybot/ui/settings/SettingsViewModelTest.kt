package com.zoffl.mybot.ui.settings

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
        page: (SettingsPage) -> Unit = {},
        release: () -> Unit = {},
        backup: suspend () -> String = { "backup.tar.gz" },
    ) = SettingsActions(page, { ProviderCatalog() }, null, null, {}, release,
        ProviderLogin { _, _ -> ProviderCatalog() }, { ProviderCatalog() }, {}, {}, load, save, backup)

    private fun model(scope: CoroutineScope, service: AppStateService, actions: SettingsActions) =
        SettingsViewModel().apply { bind(service, scope, actions); enter(SettingsPage.Home) }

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
        assertEquals(ProviderRoute.Authentication("native", "oauth", null), model.state.providerRoute)
        model.providerBack()
        runCurrent()
        assertNull(model.state.providerRoute)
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
        assertEquals(ProviderRoute.ProviderMethods("native"), model.state.providerRoute)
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
        assertEquals(saved, model.state.savedBackup)
        assertEquals("bad host", model.state.backup.host)
        assertFalse(model.state.backupError.isNullOrBlank())
        assertTrue(model.state.enabled)
    }

    @Test
    fun savingNormalizesFieldsAndNavigatesOnlyAfterTheWriteSucceeds() = runTest {
        val service = AppStateService()
        val finished = CompletableDeferred<Unit>()
        val writes = mutableListOf<BackupConnection>()
        val pages = mutableListOf<SettingsPage>()
        val model = model(this, service, actions(save = { writes.add(it); finished.await() }, page = pages::add))
        model.loadBackup()
        model.editBackup(BackupConnection(" new.example.com ", " 2022 ", " user ", " secret ", " /archives "))
        model.saveConnection()
        model.saveConnection()
        runCurrent()
        assertEquals(listOf(BackupConnection("new.example.com", "2022", "user", " secret ", "/archives")), writes)
        assertTrue(pages.isEmpty())
        assertTrue(service.state.value.settingsSaving)
        finished.complete(Unit)
        runCurrent()
        assertEquals(listOf(SettingsPage.Home), pages)
        assertEquals("Backup settings saved.", model.state.notice)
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
        assertEquals(saved, model.state.savedBackup)
        assertEquals(draft, model.state.backup)
        assertEquals("Could not save the backup settings. Try again.", model.state.backupError)
        assertTrue(model.state.enabled)
        model.saveConnection()
        runCurrent()
        assertEquals(draft, model.state.savedBackup)
        assertNull(model.state.backupError)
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
        model.bind(second, this, actions(load = { updated }))
        model.enter(SettingsPage.BackupConnection)
        model.loadBackup()
        assertEquals(updated, model.state.backup)
        assertNull(model.state.backupError)
        assertFalse(second.state.value.settingsSaving)
    }
}
