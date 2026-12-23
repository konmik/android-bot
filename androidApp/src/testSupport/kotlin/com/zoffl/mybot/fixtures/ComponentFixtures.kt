package com.zoffl.mybot.fixtures

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupArtifact
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.stateful.backup.ProjectBackup
import com.zoffl.mybot.stateful.chat.ChatAttachmentStore
import com.zoffl.mybot.stateful.chat.ChatConversationData
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.device.VirtualScreenPreviewState
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.device.VirtualScreenSettingsState
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.permissions.PermissionGrantWorkflow
import com.zoffl.mybot.stateful.projects.BackupReservation
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistryState
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.projects.SessionBackupReservation
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.mybot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

fun mockDispatchers(
    io: CoroutineDispatcher = Dispatchers.Unconfined,
    main: CoroutineDispatcher = io,
    mainImmediate: CoroutineDispatcher = main,
): AppDispatchers = mockk {
    every { this@mockk.io } returns io
    every { this@mockk.main } returns main
    every { this@mockk.mainImmediate } returns mainImmediate
}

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
    every { initialize() } just Runs
    coEvery { refresh() } just Runs
    coEvery { requested(any()) } just Runs
}

fun fixtureReadiness(providers: StateFlow<ProviderState>, device: StateFlow<DeviceState>, credentials: StateFlow<CredentialStatus>, search: StateFlow<SearchState>, dispatcher: CoroutineDispatcher,
    permissions: AppPermissions = mockPermissions()): SetupReadiness =
    SetupReadiness(mockProviders(providers), mockDeviceControl(device), mockCredentials(credentials), mockSearch(search), permissions, mockDispatchers(dispatcher))

fun mockProjects(state: StateFlow<ProjectChatsState>): ProjectChats = mockk {
    every { this@mockk.state } returns state
    every { rejectedPrompts } returns emptyFlow()
}

fun fixtureMain(projects: StateFlow<ProjectsState>, readiness: SetupReadiness, permissions: AppPermissions = mockPermissions()) =
    MainViewModel(mockProjects(MutableStateFlow(ProjectChatsState(projects.value))), readiness, PermissionGrantWorkflow(permissions, mockDispatchers()))

fun fixtureHome(
    providers: ProviderModelsClient,
    device: StateFlow<DeviceState>,
    settings: BackupSettings,
    lock: ProjectLock = mockk {
        every { reserveBackup() } returns Result.Success(BackupReservation(1L))
        every { releaseBackup(any()) } just Runs
    },
    sessions: ProjectSessionRegistry = mockk {
        coEvery { reserveAllForBackup() } returns Result.Success(SessionBackupReservation(1L))
        coEvery { releaseAllForBackup(any()) } just Runs
    },
    archive: BackupArchive = mockk {
        coEvery { create() } returns Result.Success(BackupArtifact("backup.zip"))
        coEvery { remove(any()) } returns Result.Success(Unit)
    },
    sftp: BackupSftp = mockk {
        coEvery { upload(any(), any()) } returns Result.Success(Unit)
    },
) = SettingsHomeViewModel(
    providers,
    mockDeviceControl(device),
    settings,
    ProjectBackup(settings, lock, sessions, archive, sftp, mockDispatchers()),
)

fun fixtureDevice(
    device: StateFlow<DeviceState>,
    virtualScreen: StateFlow<VirtualScreenSettingsState> = MutableStateFlow(VirtualScreenSettingsState.Loaded(alwaysOn = false)),
) = DeviceControlViewModel(mockDeviceControl(device), mockVirtualScreenSettings(virtualScreen))

fun mockVirtualScreenSettings(
    state: StateFlow<VirtualScreenSettingsState> = MutableStateFlow(VirtualScreenSettingsState.Loaded(alwaysOn = false)),
): VirtualScreenSettings = mockk {
    every { this@mockk.state } returns state
    coEvery { ensureLoaded() } just Runs
    coEvery { setAlwaysOn(any()) } returns Result.Success(Unit)
}

fun mockAdbAuthorizationTimeout(state: StateFlow<AdbAuthorizationTimeoutState> = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = true))): AdbAuthorizationTimeout = mockk {
    every { this@mockk.state } returns state
    every { startObserving() } just Runs
    coEvery { refresh() } just Runs
}

fun mockAdbConnection(state: StateFlow<AdbConnectionState> = MutableStateFlow(AdbConnectionState.Disconnected())): AdbConnection = mockk {
    every { this@mockk.state } returns state
}

fun mockVirtualScreenPreview(
    state: StateFlow<VirtualScreenPreviewState> = MutableStateFlow(VirtualScreenPreviewState.Hidden),
): VirtualScreenPreview = mockk {
    every { this@mockk.state } returns state
    every { toggle() } just Runs
    every { hide() } just Runs
    every { attachSurface(any()) } just Runs
    every { detachSurface(any()) } just Runs
}

fun fixtureAdb(
    device: StateFlow<DeviceState>,
    setup: StateFlow<AdbSetupState>,
    pairing: StateFlow<PairingStatus>,
    timeout: StateFlow<AdbAuthorizationTimeoutState> = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = true)),
    permissions: AppPermissions = mockPermissions(),
    pairingLauncher: AdbPairingLauncher = mockk(relaxed = true),
): AdbSetupViewModel {
    val owner = mockk<AndroidAdbSetup> {
        every { state } returns setup
    }
    val statuses = mockk<AdbPairing> {
        every { state } returns pairing
    }
    return AdbSetupViewModel(mockDeviceControl(device), owner, statuses, mockAdbAuthorizationTimeout(timeout), permissions, pairingLauncher)
}

fun fixtureInformation(appVersion: String?, monitor: DeviceSystemMonitor) =
    AppInformationViewModel(
        mockk<AndroidAppVersion> {
            coEvery { read() } returns (appVersion?.let { Result.Success(it) } ?: Result.Failure("Unavailable"))
        },
        monitor,
    )

fun fixtureProviderAuth(
    session: ProviderModelsClient,
    authentication: ProviderAuthentication,
    browser: AndroidBrowserLauncher,
    clipboard: AndroidClipboard,
    providerId: String,
    method: String,
    savedState: SavedStateHandle = SavedStateHandle(),
) = ProviderAuthViewModel(session, authentication, browser, clipboard, savedState.apply { set("provider", providerId); set("method", method) })

fun fixtureProviderSelection(session: ProviderModelsClient) = ProviderSelectionViewModel(session)

fun fixtureSearchEngine(settings: StoredWebSearch, engineId: String, adding: Boolean) = SearchEngineViewModel(settings, SavedStateHandle(mapOf("engine-id" to engineId, "adding" to adding)))

fun fixtureSearchCatalogue(providers: List<SearchEngine>): SearchEngineCatalogue = mockk {
    coEvery { load() } returns Result.Success(providers)
    every { find(any()) } answers {
        val id = firstArg<String>()
        providers.firstOrNull { it.id == id }
    }
}

fun fixtureChat(
    saved: SavedStateHandle,
    cwd: String?,
    sessions: StateFlow<ProjectChatsState>,
    actions: ProjectSession,
    chat: Result<StateFlow<ProjectSessionState>, String>,
    dictation: Dictation,
    importAttachment: suspend (Uri) -> Result<ChatImage, String>,
    cameraCaptures: CameraCaptures = CameraCaptures(mockk(), mockDispatchers()),
    openingProjects: ProjectChats? = null,
    virtualScreenPreview: VirtualScreenPreview = mockVirtualScreenPreview(),
): ChatViewModel {
    val images = mockk<StoredChatImages> { coEvery { import(any(), any()) } coAnswers { importAttachment(secondArg()) } }
    val directory = cwd ?: "/workspace"
    val projectFolder = directory.takeIf { it != "/workspace" }?.removePrefix("/projects/")
    val mergeScope = CoroutineScope(Dispatchers.Unconfined)
    val mergedSessions: StateFlow<ProjectChatsState> = when (chat) {
        is Result.Success -> combine(sessions, chat.value) { s, c ->
            s.copy(sessions = s.sessions + (directory to c))
        }.stateIn(mergeScope, SharingStarted.Eagerly, sessions.value.copy(sessions = sessions.value.sessions + (directory to chat.value.value)))
        is Result.Failure -> sessions
    }
    val projects = openingProjects ?: mockProjects(mergedSessions).also { mock ->
        coEvery { mock.select(projectFolder) } returns chat.map { directory }
        coEvery { mock.send(directory, any()) } coAnswers { actions.send(secondArg()) }
        coEvery { mock.steer(directory, any()) } coAnswers { actions.steer(secondArg()) }
        coEvery { mock.stop(directory) } coAnswers { actions.stop() }
        coEvery { mock.clear(directory) } coAnswers { actions.clear() }
        coEvery { mock.loadOlder(directory) } coAnswers { actions.loadOlder() }
    }
    val registryState = when (chat) {
        is Result.Success -> chat.value.map { ProjectSessionRegistryState(sessions = mapOf(directory to it)) }
            .stateIn(mergeScope, SharingStarted.Eagerly, ProjectSessionRegistryState(sessions = mapOf(directory to chat.value.value)))
        is Result.Failure -> MutableStateFlow(ProjectSessionRegistryState())
    }
    val registry = mockk<ProjectSessionRegistry> { every { state } returns registryState }
    val store = mockk<ProjectStore> { coEvery { ensureSessionIdForCwd(any()) } returns Result.Success("fixture") }
    val attachmentStore = ChatAttachmentStore(registry, ProjectLock(mockDispatchers()), store, images, cameraCaptures)
    saved["project-folder"] = projectFolder
    return ChatViewModel(saved, projects, dictation, attachmentStore, virtualScreenPreview)
}

fun mockConversation(state: StateFlow<ProjectSessionState>, actions: ProjectSession): ProjectSession {
    every { actions.state } returns state
    return actions
}
