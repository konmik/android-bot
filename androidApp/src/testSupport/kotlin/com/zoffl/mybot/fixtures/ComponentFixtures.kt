package com.zoffl.mybot.fixtures

import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery
import io.mockk.just
import io.mockk.Runs
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.backup.ProjectBackup
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupFiles
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.stateful.projects.BackupReservation
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import java.io.File
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.RetainedChatDraft
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.DictationSession
import com.zoffl.mybot.ui.chat.DictationSessions
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.updateAndGet

fun mockDeviceControl(state: StateFlow<DeviceState>): AndroidDeviceControl = mockk {
    every { this@mockk.state } returns state
}

fun mockSearch(state: StateFlow<SearchState>, load: suspend () -> Result<Unit, String> = { Result.Success(Unit) }): StoredWebSearch = mockk {
    every { this@mockk.state } returns state
    coEvery { this@mockk.load() } coAnswers { load() }
}

fun mockProviders(state: StateFlow<ProviderState>): ProviderModelsClient = mockk {
    every { this@mockk.state } returns state
}

fun mockCredentials(state: StateFlow<CredentialStatus>): ScreenCredentials = mockk {
    every { this@mockk.state } returns state
}

fun mockPermissions(state: StateFlow<AppPermissionState> = MutableStateFlow(AppPermissionState(emptyList()))): AppPermissions = mockk {
    every { this@mockk.state } returns state
    every { refresh() } just Runs
    every { requested(any()) } just Runs
}

fun fixtureReadiness(providers: StateFlow<ProviderState>, device: StateFlow<DeviceState>, credentials: StateFlow<CredentialStatus>, search: StateFlow<SearchState>, dispatcher: CoroutineDispatcher,
    permissions: AppPermissions = mockPermissions()): SetupReadiness =
    SetupReadiness(mockProviders(providers), mockDeviceControl(device), mockCredentials(credentials), mockSearch(search), permissions, dispatcher)

fun mockProjects(state: StateFlow<ProjectChatsState>, conversation: (String) -> Result<ProjectSession, String> = { Result.Failure("No fixture conversation") }): ProjectChats = mockk {
    every { this@mockk.state } returns state
    every { context(any()) } answers { conversation(firstArg()) }
}

fun mockProjectRepository(state: StateFlow<ProjectsState>): StoredProjectRepository = mockk {
    every { this@mockk.state } returns state
}

fun fixtureMain(projects: StateFlow<ProjectsState>, readiness: SetupReadiness, permissions: AppPermissions = mockPermissions()) =
    MainViewModel(mockProjectRepository(projects), readiness, permissions)

fun fixtureHome(
    providers: ProviderModelsClient,
    device: StateFlow<DeviceState>,
    settings: BackupSettings,
    dispatcher: CoroutineDispatcher,
    sessions: ProjectSessionRegistry = mockk {
        every { reserveBackup() } returns Result.Success(BackupReservation())
        coEvery { releaseBackup(any()) } just Runs
    },
    files: BackupFiles = mockk {
        every { create() } returns Result.Success(File("backup.zip"))
        every { remove(any()) } returns Result.Success(Unit)
    },
    archive: BackupArchive = mockk {
        coEvery { write(any()) } returns Result.Success(Unit)
    },
    sftp: BackupSftp = mockk {
        coEvery { upload(any(), any()) } returns Result.Success(Unit)
    },
) = SettingsHomeViewModel(
    providers,
    mockDeviceControl(device),
    settings,
    ProjectBackup(settings, sessions, files, archive, sftp, dispatcher),
)

fun fixtureDevice(device: StateFlow<DeviceState>) = DeviceControlViewModel(mockDeviceControl(device))

fun mockAdbAuthorizationTimeout(state: StateFlow<AdbAuthorizationTimeoutState> = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = true))): AdbAuthorizationTimeout = mockk {
    every { this@mockk.state } returns state
    coEvery { refresh() } just Runs
    coEvery { observe() } coAnswers { awaitCancellation() }
}

fun mockAdbConnection(state: StateFlow<AdbConnectionState> = MutableStateFlow(AdbConnectionState())): AdbConnection = mockk {
    every { this@mockk.state } returns state
}

fun fixtureAdb(savedState: SavedStateHandle, device: StateFlow<DeviceState>, setup: StateFlow<AdbSetupState>, pairing: StateFlow<PairingStatus>,
    timeout: StateFlow<AdbAuthorizationTimeoutState> = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = true))): AdbSetupViewModel {
    val owner = mockk<AndroidAdbSetup> {
        every { state } returns setup
    }
    val statuses = mockk<AdbPairing> {
        every { state } returns pairing
    }
    return AdbSetupViewModel(savedState, mockDeviceControl(device), owner, statuses, mockAdbAuthorizationTimeout(timeout))
}

fun fixtureInformation(appVersion: String?, monitor: DeviceSystemMonitor, operationScope: CoroutineScope? = null) =
    AppInformationViewModel(mockk<AndroidAppVersion> { every { read() } returns appVersion }, monitor, operationScope)

fun fixtureProviderAuth(session: ProviderModelsClient, interaction: AndroidProviderInteraction, providerId: String, method: String, observationScope: CoroutineScope? = null, savedState: SavedStateHandle = SavedStateHandle()) =
    ProviderAuthViewModel(session, interaction, observationScope, savedState.apply { set("provider", providerId); set("method", method) })

fun fixtureProviderSelection(session: ProviderModelsClient) = ProviderSelectionViewModel(session)

fun fixtureSearchEngine(settings: StoredWebSearch, engineId: String, adding: Boolean) = SearchEngineViewModel(settings, SavedStateHandle(mapOf("engine-id" to engineId, "adding" to adding)))

fun fixtureSearchCatalogue(providers: List<SearchEngine>): SearchEngineCatalogue = mockk {
    every { load() } returns providers
    every { find(any()) } answers {
        val id = firstArg<String>()
        providers.firstOrNull { it.id == id }
    }
}

fun fixtureChat(saved: SavedStateHandle, cwd: String?, sessions: StateFlow<ProjectChatsState>, actions: ProjectSession,
    chat: Result<StateFlow<ProjectSessionState>, String>, dictation: DictationSession, hasMicrophonePermission: () -> Boolean,
    importAttachment: suspend (Uri) -> Result<ChatImage, String>, cameraCaptures: CameraCaptures = CameraCaptures(mockk()),
    projectStore: ProjectStore = mockk { coEvery { readInstructions(any()) } returns Result.Success(null) },
    openingProjects: ProjectChats? = null): ChatViewModel {
    coEvery { actions.importImage(any()) } coAnswers { importAttachment(firstArg()) }
    val directory = cwd ?: "/workspace"
    val projectFolder = directory.takeIf { it != "/workspace" }?.removePrefix("/projects/")
    val conversation = chat.map { mockConversation(it, actions) }
    val projects = mockProjects(sessions) { requestedCwd ->
        check(requestedCwd == directory)
        conversation
    }
    coEvery { projects.select(projectFolder) } returns chat.map { directory }
    saved["project-folder"] = projectFolder
    return ChatViewModel(saved, openingProjects ?: projects, mockk<DictationSessions> { every { create() } returns dictation }, mockk<AndroidMicrophonePermission> { every { granted() } answers { hasMicrophonePermission() } }, cameraCaptures,
        projectStore)
}

fun mockConversation(state: StateFlow<ProjectSessionState>, actions: ProjectSession): ProjectSession {
    val retainedDraft = MutableStateFlow<RetainedChatDraft?>(null)
    every { actions.state } returns state
    every { actions.restoreDraft(any()) } answers {
        val savedDraft = firstArg<ChatPrompt>()
        checkNotNull(retainedDraft.updateAndGet { it ?: RetainedChatDraft(savedDraft, 0) })
    }
    every { actions.retainDraft(any()) } answers {
        val prompt = firstArg<ChatPrompt>()
        retainedDraft.updateAndGet {
            if (it?.prompt == prompt) it else RetainedChatDraft(prompt, (it?.revision ?: 0) + 1)
        }
    }
    return actions
}
