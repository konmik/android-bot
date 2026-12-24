package com.zoffl.android.bot.gateway.analytics

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.fixtures.fixtureReadiness
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import com.zoffl.android.bot.fixtures.mockDeviceControl
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.fixtures.mockProjects
import com.zoffl.android.bot.fixtures.mockSearch
import com.zoffl.android.bot.fixtures.mockVirtualScreenPreview
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.backup.BackupArtifact
import com.zoffl.android.bot.gateway.backup.BackupSftp
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.ProjectDiskSnapshot
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.backup.BackupRunError
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.stateful.backup.ProjectBackupState
import com.zoffl.android.bot.stateful.chat.ChatAttachmentStore
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.projects.BackupReservation
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.projects.SessionBackupReservation
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.readiness.SetupReady
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.search.LoadedSearchEngine
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.ui.AppViewModel
import com.zoffl.android.bot.ui.chat.ChatViewModel
import com.zoffl.android.bot.ui.projectdetails.ProjectDetailsViewModel
import com.zoffl.android.bot.ui.projects.NewProjectViewModel
import com.zoffl.android.bot.ui.readyProvider
import com.zoffl.android.bot.ui.readySearch
import com.zoffl.android.bot.ui.settings.ProviderScenario
import com.zoffl.android.bot.ui.settings.defaultmodel.DefaultModelViewModel
import com.zoffl.android.bot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorUiState
import com.zoffl.android.bot.ui.settings.providereditor.ProviderEditorViewModel
import com.zoffl.android.bot.ui.settings.providerFixtureState
import com.zoffl.android.bot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AnalyticsWiringTest {
    private fun withMainStore(block: suspend TestScope.(TestDispatcher, ViewModelStore) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        try {
            block(dispatcher, store)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun appViewModelTracksSetupCompletionWhenReady() = withMainStore { dispatcher, store ->
        val providers = MutableStateFlow<ProviderState>(Readiness.NotSetUp)
        val readiness = fixtureReadiness(
            providers,
            MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())),
            MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))),
            MutableStateFlow<SearchState>(readySearch()),
            dispatcher,
        )
        val projects = mockProjects(MutableStateFlow(ProjectChatsState())).apply {
            coEvery { initialize() } returns Result.Success(Unit)
        }
        val tracker = mockAnalyticsTracker()
        val vm = AppViewModel(readiness, mockSearch(MutableStateFlow(readySearch())), mockPermissions(), projects, tracker)
        store.put("app", vm)
        runCurrent()
        verify(exactly = 0) { tracker.trackSetupCompletedIfReady(any()) }

        providers.value = readyProvider()
        runCurrent()
        verify(exactly = 1) { tracker.trackSetupCompletedIfReady(match { it is SetupReady }) }
    }

    @Test
    fun projectAndChatViewModelsTrackCreateDeleteSendAndDictation() = withMainStore { dispatcher, store ->
        val tracker = mockAnalyticsTracker()
        val readiness = fixtureReadiness(
            MutableStateFlow(readyProvider()),
            MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState())),
            MutableStateFlow<CredentialStatus>(Readiness.Ready(ScreenCredentialState(CredentialKind.None))),
            MutableStateFlow<SearchState>(readySearch()),
            dispatcher,
        )
        val projectFlow = MutableStateFlow(ProjectChatsState(projects = ProjectsState(listOf(Project("Alpha", "alpha"))), loaded = true))
        val projects = mockProjects(projectFlow).apply {
            coEvery { initialize() } returns Result.Success(Unit)
            coEvery { create("Alpha", "alpha") } returnsMany listOf(Result.Failure("Exists"), Result.Success(Project("Alpha", "alpha")))
            coEvery { delete("alpha") } returnsMany listOf(Result.Failure("Busy"), Result.Success(Unit))
            coEvery { select(any()) } returns Result.Success(OPEN_CHAT_CWD)
            coEvery { send(OPEN_CHAT_CWD, any()) } returnsMany listOf(Result.Failure("Offline"), Result.Success(Unit))
            coEvery { send("/projects/alpha", any()) } returns Result.Success(Unit)
            coEvery { steer(any(), any()) } returns Result.Success(Unit)
        }

        val newVm = NewProjectViewModel(readiness, projects, tracker).also { store.put("new", it) }
        newVm.create("Alpha", "alpha").assertFailure()
        newVm.create("Alpha", "alpha").assertSuccess()
        verify(exactly = 1) { tracker.trackBotCreated() }

        val monitor = mockk<DeviceSystemMonitor> { coEvery { projectDisk("alpha") } returns Result.Success(ProjectDiskSnapshot()) }
        val schedules = mockk<ScheduleTasks> {
            every { state } returns MutableStateFlow(ScheduleState.Ready(emptyMap()))
            coEvery { tasks() } returns Result.Success(emptyList())
        }
        val detailsVm = ProjectDetailsViewModel(SavedStateHandle(mapOf("project-folder" to "alpha")), projects, monitor, schedules, tracker)
            .also { store.put("details", it) }
        detailsVm.delete().assertFailure()
        detailsVm.delete().assertSuccess()
        verify(exactly = 1) { tracker.trackBotDeleted() }

        val dictation = mockk<Dictation>(relaxed = true) {
            every { state } returns MutableStateFlow(DictationState.Idle())
            every { consumeTranscript("t-miss", any()) } returns false
            every { consumeTranscript("t-hit", any()) } returns true
        }
        val openChat = ChatViewModel(SavedStateHandle(), projects, dictation, mockk<ChatAttachmentStore>(relaxed = true), mockVirtualScreenPreview(), tracker)
            .also { store.put("open", it) }
        val botChat = ChatViewModel(SavedStateHandle(mapOf("project-folder" to "alpha")), projects, dictation, mockk<ChatAttachmentStore>(relaxed = true), mockVirtualScreenPreview(), tracker)
            .also { store.put("bot", it) }

        openChat.send(ChatPrompt("fail", emptyList())).assertFailure()
        openChat.send(ChatPrompt("ok", emptyList())).assertSuccess()
        openChat.steer(ChatPrompt("steer", emptyList())).assertSuccess()
        botChat.send(ChatPrompt("img", listOf(ChatImage("/p.png", "image/png")))).assertSuccess()
        assertFalse(openChat.consumeDictation("t-miss"))
        assertTrue(openChat.consumeDictation("t-hit"))

        verify(exactly = 1) { tracker.trackChatMessageSent(true, false) }
        verify(exactly = 1) { tracker.trackChatMessageSent(false, true) }
        verify(exactly = 1) { tracker.trackVoiceDictationCompleted() }
    }

    @Test
    fun providerAuthEditorAndDefaultModelTrackSetupStepsAndRejectStaleTokens() = withMainStore { _, store ->
        val tracker = mockAnalyticsTracker()
        val model = AvailableModel("p1", "m1", "Model 1")
        val catalog = ProviderCatalog(
            providers = listOf(
                ModelProvider("p1", "P1", false, listOf(ProviderMethod("api_key", "API key", "", true, false)), null),
            ),
            models = listOf(model),
            connectedDraftId = "d1",
        )
        val browser = mockk<AndroidBrowserLauncher>(relaxed = true)
        val clipboard = mockk<AndroidClipboard>(relaxed = true)

        val authFail = ProviderScenario().apply { loginAction = { _, _ -> Result.Failure("Denied") } }
        ProviderAuthViewModel(authFail.mock, authFail.authentication, browser, clipboard, SavedStateHandle(mapOf("provider" to "p1", "method" to "oauth")), tracker)
            .also { store.put("auth-fail", it) }
        val authOk = ProviderScenario().apply { loginAction = { _, _ -> Result.Success(catalog) } }
        ProviderAuthViewModel(authOk.mock, authOk.authentication, browser, clipboard, SavedStateHandle(mapOf("provider" to "p1", "method" to "oauth")), tracker)
            .also { store.put("auth-ok", it) }
        val cancelGate = CompletableDeferred<Unit>()
        val authCancelled = ProviderScenario().apply {
            coEvery { authentication.signIn("p1", "oauth", any(), any(), any()) } coAnswers {
                cancelGate.await()
                Result.Success(Unit)
            }
        }
        val cancelledAuthVm = ProviderAuthViewModel(authCancelled.mock, authCancelled.authentication, browser, clipboard, SavedStateHandle(mapOf("provider" to "p1", "method" to "oauth")), tracker)
            .also { store.put("auth-cancel", it) }
        runCurrent()
        cancelledAuthVm.cancel()
        cancelGate.complete(Unit)
        runCurrent()
        verify(exactly = 1) { tracker.trackProviderAuthCompleted("oauth") }

        val editorScenario = ProviderScenario().apply {
            state.value = providerFixtureState(catalog.copy(connectedDraftId = null))
            coEvery { authentication.previewPrompt("p1", "api_key") } returns Result.Success(null)
            coEvery { authentication.signIn("p1", "api_key", "d1", any(), any()) } returnsMany listOf(Result.Failure("Bad key"), Result.Success(Unit))
            coEvery { mock.saveProvider("d1") } returns Result.Success(Unit)
            coEvery { mock.selectProviderDefault("p1") } returnsMany listOf(Result.Failure(UiText.Literal("Fail")), Result.Success(Unit))
        }
        val editor = ProviderEditorViewModel(editorScenario.mock, editorScenario.authentication, SavedStateHandle(mapOf("provider" to "p1", "draft-id" to "d1")), tracker)
            .also { store.put("editor", it) }
        runCurrent()
        editor.submitApiKey()
        runCurrent()
        verify(exactly = 0) { tracker.trackProviderAuthCompleted("api_key") }
        editor.submitApiKey()
        runCurrent()
        verify(exactly = 1) { tracker.trackProviderAuthCompleted("api_key") }

        val staleConnectGate = CompletableDeferred<Unit>()
        val staleEditorScenario = ProviderScenario().apply {
            state.value = providerFixtureState(catalog.copy(connectedDraftId = null))
            coEvery { authentication.previewPrompt("p1", "api_key") } returns Result.Success(null)
            coEvery { authentication.signIn("p1", "api_key", "d2", any(), any()) } coAnswers {
                staleConnectGate.await()
                Result.Success(Unit)
            }
            coEvery { mock.discardProvider("d2") } returns Result.Success(Unit)
        }
        val staleEditor = ProviderEditorViewModel(staleEditorScenario.mock, staleEditorScenario.authentication, SavedStateHandle(mapOf("provider" to "p1", "draft-id" to "d2")), tracker)
            .also { store.put("editor-stale", it) }
        runCurrent()
        staleEditor.submitApiKey()
        runCurrent()
        staleEditor.discard()
        staleConnectGate.complete(Unit)
        runCurrent()
        verify(exactly = 1) { tracker.trackProviderAuthCompleted("api_key") }

        editorScenario.state.value = providerFixtureState(catalog)
        runCurrent()
        editor.save()
        runCurrent()
        verify(exactly = 0) { tracker.trackDefaultModelSelected() }
        editor.save()
        runCurrent()
        assertTrue(editor.state.value is ProviderEditorUiState.Saved)
        verify(exactly = 1) { tracker.trackDefaultModelSelected() }

        val cancelSaveGate = CompletableDeferred<Unit>()
        val cancelSaveScenario = ProviderScenario().apply {
            state.value = providerFixtureState(catalog.copy(connectedDraftId = "d3"))
            coEvery { mock.saveProvider("d3") } coAnswers {
                cancelSaveGate.await()
                Result.Success(Unit)
            }
        }
        val cancelSaveStore = ViewModelStore()
        val cancelSaveEditor = ProviderEditorViewModel(cancelSaveScenario.mock, cancelSaveScenario.authentication, SavedStateHandle(mapOf("provider" to "p1", "draft-id" to "d3")), tracker)
            .also { cancelSaveStore.put("editor-cancel", it) }
        runCurrent()
        cancelSaveEditor.save()
        runCurrent()
        cancelSaveStore.clear()
        runCurrent()
        assertTrue(cancelSaveEditor.state.value is ProviderEditorUiState.Ready)
        verify(exactly = 1) { tracker.trackDefaultModelSelected() }

        val defaultScenario = ProviderScenario().apply {
            state.value = providerFixtureState(catalog)
            queryAction = { Result.Success(catalog) }
            saveAction = { Result.Failure("Error") }
        }
        val defaultVm = DefaultModelViewModel(defaultScenario.mock, tracker).also { store.put("default", it) }
        runCurrent()
        defaultVm.select(modelRefOf(model)).assertFailure()
        verify(exactly = 1) { tracker.trackDefaultModelSelected() }
        defaultScenario.saveAction = { Result.Success(catalog) }
        defaultVm.select(modelRefOf(model)).assertSuccess()
        verify(exactly = 2) { tracker.trackDefaultModelSelected() }
    }

    @Test
    fun searchCredentialAndBackupViewModelsTrackExpectedAnalytics() = withMainStore { dispatcher, store ->
        val tracker = mockAnalyticsTracker()
        val engine = SearchEngine("braveapi", "Brave", hasApiKey = true, requiresKey = true)
        val searchStore = mockk<StoredWebSearch> {
            every { state } returns MutableStateFlow(Readiness.NotSetUp)
            coEvery { loadEngine("braveapi") } returns Result.Success(LoadedSearchEngine(engine, ""))
            coEvery { saveEngine("braveapi", "k", true) } returnsMany listOf(Result.Failure(UiText.Literal("Bad")), Result.Success(Unit))
        }
        val searchVm = SearchEngineViewModel(searchStore, SavedStateHandle(mapOf("engine-id" to "braveapi", "adding" to true)), tracker)
            .also { store.put("search", it) }
        runCurrent()
        searchVm.save("k", true).assertFailure()
        searchVm.save("k", true).assertSuccess()
        verify(exactly = 1) { tracker.trackWebSearchConfigured("braveapi") }

        val credentials = mockk<ScreenCredentials> {
            every { state } returns MutableStateFlow(Readiness.NotSetUp)
            coEvery { initialize() } just Runs
            coEvery { save(CredentialKind.Pin, "1234") } returnsMany listOf(Result.Failure("Fail"), Result.Success(Unit))
        }
        val credVm = ScreenCredentialViewModel(credentials, tracker).also { store.put("cred", it) }
        credVm.save(CredentialKind.Pin, "1234").assertFailure()
        credVm.save(CredentialKind.Pin, "1234").assertSuccess()
        verify(exactly = 1) { tracker.trackScreenCredentialSaved(CredentialKind.Pin) }

        val backupSettings = mockk<BackupSettings> {
            every { state } returns MutableStateFlow(BackupSettingsState.Unloaded)
            coEvery { load() } returns Result.Failure("Skip")
        }
        val backup = mockk<ProjectBackup> {
            every { state } returns MutableStateFlow(ProjectBackupState.Idle)
            coEvery { run() } returnsMany listOf(
                Result.Failure(BackupRunError.AlreadyRunning),
                Result.Failure(BackupRunError.Failed("Upload failed")),
                Result.Success("backup.zip"),
            )
        }
        val homeVm = SettingsHomeViewModel(
            mockk { every { state } returns MutableStateFlow(Readiness.NotSetUp) },
            mockDeviceControl(MutableStateFlow(Readiness.NotSetUp)),
            backupSettings,
            backup,
            tracker,
        ).also { store.put("home", it) }
        assertEquals("A backup is already running.", homeVm.runBackup().assertFailure())
        assertEquals("Upload failed", homeVm.runBackup().assertFailure())
        assertEquals("backup.zip", homeVm.runBackup().assertSuccess())
        verify(exactly = 1) { tracker.trackBackupFinished(false) }
        verify(exactly = 1) { tracker.trackBackupFinished(true) }

        val uploadGate = CompletableDeferred<Unit>()
        val connection = BackupConnection("backup.example.test", "22", "user", "secret", "/archives")
        val realBackup = ProjectBackup(
            settings = mockk {
                every { state } returns MutableStateFlow(BackupSettingsState.Loaded(connection))
                coEvery { load() } returns Result.Success(connection)
            },
            lock = mockk {
                every { reserveBackup() } returns Result.Success(BackupReservation(1L))
                every { releaseBackup(any()) } just Runs
            },
            sessions = mockk {
                coEvery { reserveAllForBackup() } returns Result.Success(SessionBackupReservation(1L))
                coEvery { releaseAllForBackup(any()) } just Runs
            },
            archive = mockk {
                coEvery { create() } returns Result.Success(BackupArtifact("b.zip"))
                coEvery { remove(any()) } returns Result.Success(Unit)
            },
            sftp = mockk {
                coEvery { upload(any(), any()) } coAnswers {
                    uploadGate.await()
                    Result.Success(Unit)
                }
            },
            dispatchers = mockDispatchers(dispatcher),
        )
        val firstRun = async { realBackup.run() }
        runCurrent()
        assertEquals(BackupRunError.AlreadyRunning, realBackup.run().assertFailure())
        uploadGate.complete(Unit)
        assertEquals("b.zip", firstRun.await().assertSuccess())
    }
}
