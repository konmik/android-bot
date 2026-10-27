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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private data class TestSettingsActions(
    val loadProviders: suspend () -> ProviderCatalog,
    val queryProviders: (suspend (com.zoffl.mybot.settings.ProviderQuery) -> ProviderCatalog)?,
    val refreshProviders: (suspend () -> ProviderCatalog)?,
    val cancelProviderRefresh: () -> Unit,
    val releaseProviders: () -> Unit,
    val loginProvider: ProviderLogin,
    val setDefaultModel: suspend (com.zoffl.mybot.settings.ModelRef) -> ProviderCatalog,
    val cancelAuth: () -> Unit,
    val onBack: () -> Unit,
    val loadBackup: suspend () -> BackupConnection,
    val saveBackup: suspend (BackupConnection) -> Unit,
    val onBackup: suspend () -> String,
)

private class SettingsModels(service: AppStateService, saved: SavedStateHandle = SavedStateHandle()) {
    val navigation = SettingsViewModel(service, saved)
    val backup = com.zoffl.mybot.ui.settings.backupconnection.BackupSettingsViewModel(service)
    val providers = com.zoffl.mybot.ui.settings.providers.ProviderSettingsViewModel(service)
    val authentication = com.zoffl.mybot.ui.settings.providerauth.ProviderAuthenticationViewModel(service)
    val appState = service.state

    fun bind(actions: TestSettingsActions, scope: CoroutineScope) {
        navigation.bind(actions.onBack, scope)
        backup.bind(com.zoffl.mybot.ui.settings.backupconnection.BackupSettingsActions(actions.loadBackup, actions.saveBackup, actions.onBackup), scope)
        providers.bind(com.zoffl.mybot.ui.settings.providers.ProviderSettingsActions(actions.loadProviders, actions.queryProviders,
            actions.refreshProviders, actions.cancelProviderRefresh, actions.releaseProviders, actions.setDefaultModel), scope)
        authentication.start(actions.loginProvider, actions.cancelAuth, scope)
    }

    fun start() { backup.start(); providers.start() }
    fun leave() { authentication.leave(); providers.leave(); backup.leave() }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val saved = BackupConnection("saved.example.com", "22", "user", "password", "/backups")

    private fun actions(
        load: suspend () -> BackupConnection = { saved },
        save: suspend (BackupConnection) -> Unit = {},
        release: () -> Unit = {},
        backup: suspend () -> String = { "backup.tar.gz" },
    ) = TestSettingsActions({ ProviderCatalog() }, null, null, {}, release,
        ProviderLogin { _, _ -> ProviderCatalog() }, { ProviderCatalog() }, {}, {}, load, save, backup)

    private fun model(scope: CoroutineScope, service: AppStateService, actions: TestSettingsActions) =
        SettingsModels(service).apply { bind(actions, scope); navigation.enter(SettingsDestination.Home()) }

    @Test
    fun loadingSurvivesRebindingAndObservesNavigationWithoutScreenCoroutines() = runTest {
        val loaded = CompletableDeferred<BackupConnection>()
        var loads = 0
        val service = AppStateService()
        val model = model(backgroundScope, service, actions(load = { loads++; loaded.await() }))
        model.start()
        runCurrent()
        model.bind(actions(), backgroundScope)
        model.navigation.enter(SettingsDestination.Home())
        model.start()
        loaded.complete(saved)
        runCurrent()
        assertEquals(1, loads)
        assertEquals(saved, service.state.value.settings.backup)
        model.navigation.navigate(SettingsDestination.Providers())
        runCurrent()
        assertEquals(ProviderCatalog(), service.state.value.settingsCatalog)
        model.leave()
        runCurrent()
        assertNull(service.state.value.settingsCatalog)
    }

    @Test
    fun authenticationUsesTheCurrentBindingAfterActivityRecreation() = runTest {
        val service = AppStateService()
        val model = com.zoffl.mybot.ui.settings.providerauth.ProviderAuthenticationViewModel(service)
        var oldCalls = 0
        var currentCalls = 0
        model.start(ProviderLogin { _, _ -> oldCalls++; ProviderCatalog() }, {}, backgroundScope)
        runCurrent()
        model.start(ProviderLogin { _, _ -> currentCalls++; ProviderCatalog() }, {}, backgroundScope)
        service.update { it.copy(settings = it.settings.copy(providerRoute = ProviderRoute.Authentication("native", "oauth", null))) }
        runCurrent()
        assertEquals(0, oldCalls)
        assertEquals(1, currentCalls)
        assertNull(service.state.value.settings.providerRoute)
        model.leave()
    }

    @Test
    fun leavingAuthenticationCancelsImmediatelyAndIgnoresNonCancellableCompletion() = runTest {
        val selection = ProviderRoute.Selection("oauth")
        val request = ProviderRoute.Authentication("native", "oauth", selection)
        val service = AppStateService(AppState(settings = SettingsUiState(providerRoute = request)))
        val model = com.zoffl.mybot.ui.settings.providerauth.ProviderAuthenticationViewModel(service)
        val result = CompletableDeferred<ProviderCatalog>()
        var cancellations = 0
        var calls = 0
        model.start(ProviderLogin { _, _ ->
            calls++
            withContext(NonCancellable) { result.await() }
        }, { cancellations++ }, backgroundScope)
        runCurrent()
        assertEquals(1, calls)

        service.update { it.copy(settings = it.settings.copy(providerRoute = selection)) }
        runCurrent()
        assertEquals(1, cancellations)
        assertFalse(result.isCompleted)
        assertEquals(selection, service.state.value.settings.providerRoute)

        result.complete(ProviderCatalog())
        runCurrent()
        assertEquals(1, cancellations)
        assertEquals(selection, service.state.value.settings.providerRoute)
        assertNull(service.state.value.settingsCatalog)
        model.leave()
        assertEquals(1, cancellations)
    }

    @Test
    fun anotherAuthenticationCanStartBeforeTheCancelledAttemptFinishes() = runTest {
        val first = ProviderRoute.Authentication("first", "oauth", null)
        val second = ProviderRoute.Authentication("second", "oauth", null)
        val service = AppStateService(AppState(settings = SettingsUiState(providerRoute = first)))
        val model = com.zoffl.mybot.ui.settings.providerauth.ProviderAuthenticationViewModel(service)
        val result = CompletableDeferred<ProviderCatalog>()
        val calls = mutableListOf<String>()
        var cancellations = 0
        model.start(ProviderLogin { provider, _ ->
            calls.add(provider)
            if (provider == "first") withContext(NonCancellable) { result.await() } else ProviderCatalog()
        }, { cancellations++ }, backgroundScope)
        runCurrent()

        service.update { it.copy(settings = it.settings.copy(providerRoute = second)) }
        runCurrent()
        assertEquals(listOf("first", "second"), calls)
        assertEquals(1, cancellations)
        assertNull(service.state.value.settings.providerRoute)
        val catalog = service.state.value.settingsCatalog

        result.complete(ProviderCatalog(refreshing = true))
        runCurrent()
        assertEquals(catalog, service.state.value.settingsCatalog)
        assertNull(service.state.value.settings.providerRoute)
        assertEquals(1, cancellations)
        model.leave()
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
        val model = model(backgroundScope, service, actions)
        model.backup.loadBackup()
        model.navigation.chooseConfiguredProvider("native")
        runCurrent()
        assertEquals(listOf("native" to "oauth"), attempts)
        assertEquals(ProviderRoute.Authentication("native", "oauth", null), model.appState.value.settings.providerRoute)
        model.navigation.providerBack()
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
        val model = model(backgroundScope, service, actions().copy(loginProvider = ProviderLogin { _, _ ->
            attempts++
            ProviderCatalog()
        }))
        model.backup.loadBackup()
        model.navigation.chooseConfiguredProvider("native")
        runCurrent()
        assertEquals(0, attempts)
        assertEquals(ProviderRoute.ProviderMethods("native"), model.appState.value.settings.providerRoute)
    }

    @Test
    fun invalidBackupKeepsItsDraftAndNeverReplacesTheSavedDestination() = runTest {
        val service = AppStateService()
        val writes = mutableListOf<BackupConnection>()
        val model = model(backgroundScope, service, actions(save = writes::add))
        model.backup.loadBackup()
        model.backup.editBackup(saved.copy(host = "bad host"))
        model.backup.saveConnection()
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
        val model = model(backgroundScope, service, actions(save = { writes.add(it); finished.await() }))
        model.backup.loadBackup()
        model.navigation.navigate(SettingsDestination.BackupConnection())
        model.backup.editBackup(BackupConnection(" new.example.com ", " 2022 ", " user ", " secret ", " /archives "))
        model.backup.saveConnection()
        model.backup.saveConnection()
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
        val model = model(backgroundScope, service, actions(save = { if (++calls == 1) error("private reason") }))
        model.backup.loadBackup()
        val draft = saved.copy(host = "new.example.com")
        model.backup.editBackup(draft)
        model.backup.saveConnection()
        runCurrent()
        assertEquals(saved, model.appState.value.settings.savedBackup)
        assertEquals(draft, model.appState.value.settings.backup)
        assertEquals("Could not save the backup settings. Try again.", model.appState.value.settings.backupError)
        assertTrue(model.appState.value.settings.enabled)
        model.backup.saveConnection()
        runCurrent()
        assertEquals(draft, model.appState.value.settings.savedBackup)
        assertNull(model.appState.value.settings.backupError)
        assertEquals(2, calls)
    }

    @Test
    fun leavingSettingsReleasesTheWorkerAndReentryLoadsTheCurrentDestination() = runTest {
        val first = AppStateService(AppState(settingsSaving = true))
        var releases = 0
        val model = model(backgroundScope, first, actions(release = { releases++ }))
        model.backup.loadBackup()
        model.backup.editBackup(saved.copy(host = "discarded.example.com"))
        model.leave()
        assertEquals(1, releases)
        assertFalse(first.state.value.settingsSaving)

        val second = AppStateService()
        val updated = saved.copy(host = "current.example.com")
        val resumed = SettingsModels(second)
        resumed.bind(actions(load = { updated }), backgroundScope)
        resumed.navigation.enter(SettingsDestination.BackupConnection())
        resumed.backup.loadBackup()
        assertEquals(updated, resumed.appState.value.settings.backup)
        assertNull(resumed.appState.value.settings.backupError)
        assertFalse(second.state.value.settingsSaving)
    }
    @Test
    fun restoredNavigationKeepsItsPageAndProviderDestination() = runTest {
        val savedState = SavedStateHandle()
        val service = AppStateService()
        val model = SettingsModels(service, savedState)
        model.bind(actions(), backgroundScope)
        model.navigation.enter(SettingsDestination.Home())
        model.backup.loadBackup()
        model.navigation.navigate(SettingsDestination.Providers())
        model.navigation.navigateProvider(ProviderRoute.Selection("oauth"))

        val restored = SettingsModels(AppStateService(), savedState)
        restored.bind(actions(), backgroundScope)
        restored.navigation.enter(SettingsDestination.Home())
        assertEquals(SettingsDestination.Providers(), restored.appState.value.settings.page)
        assertEquals(ProviderRoute.Selection("oauth"), restored.appState.value.settings.providerRoute)
        restored.navigation.providerBack()
        assertNull(restored.appState.value.settings.providerRoute)
        restored.backup.loadBackup()
        restored.navigation.providerBack()
        assertEquals(SettingsDestination.Home(), restored.appState.value.settings.page)
    }

    @Test
    fun processRestorationReturnsToProviderSelectionInsteadOfAnAbandonedLogin() = runTest {
        val savedState = SavedStateHandle()
        val model = SettingsModels(AppStateService(), savedState)
        model.bind(actions(), backgroundScope)
        model.navigation.enter(SettingsDestination.Providers())
        val selection = ProviderRoute.Selection("oauth")
        val authentication = ProviderRoute.Authentication("native", "oauth", selection)
        model.navigation.navigateProvider(authentication)
        assertEquals(authentication, model.appState.value.settings.providerRoute)

        val restored = SettingsModels(AppStateService(), savedState)
        restored.bind(actions(), backgroundScope)
        restored.navigation.enter(SettingsDestination.Home())
        assertEquals(SettingsDestination.Providers(), restored.appState.value.settings.page)
        assertEquals(selection, restored.appState.value.settings.providerRoute)
    }

    @Test
    fun remountingTheSamePageKeepsItsBackupDraft() = runTest {
        var loads = 0
        val service = AppStateService()
        val model = model(backgroundScope, service, actions(load = { loads++; saved }))
        model.backup.loadBackup()
        model.navigation.navigate(SettingsDestination.BackupConnection())
        model.backup.pageChanged(SettingsDestination.BackupConnection())
        val draft = saved.copy(host = "draft.example.com")
        model.backup.editBackup(draft)

        model.navigation.enter(SettingsDestination.Home())
        model.backup.loadBackup()
        model.backup.pageChanged(SettingsDestination.BackupConnection())
        assertEquals(draft, model.appState.value.settings.backup)
        assertEquals(1, loads)
    }

}
