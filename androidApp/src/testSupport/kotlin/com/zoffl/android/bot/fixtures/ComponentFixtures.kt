package com.zoffl.android.bot.fixtures

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.backup.BackupArtifact
import com.zoffl.android.bot.gateway.backup.BackupSftp
import com.zoffl.android.bot.gateway.chat.CameraCaptures
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.chat.StoredChatImages
import com.zoffl.android.bot.gateway.device.AdbPairingLauncher
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.gateway.links.AndroidLinkLauncher
import com.zoffl.android.bot.gateway.monitor.AndroidAppVersion
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.search.SearchEngineCatalogue
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.stateful.chat.ChatAttachmentStore
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.device.VirtualScreenPreviewState
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.device.VirtualScreenSettingsState
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import com.zoffl.android.bot.stateful.permissions.PermissionGrantWorkflow
import com.zoffl.android.bot.stateful.projects.BackupReservation
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistryState
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.projects.SessionBackupReservation
import com.zoffl.android.bot.stateful.readiness.SetupReadiness
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import com.zoffl.android.bot.stateful.settings.TelemetrySettingsState
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.ui.chat.ChatViewModel
import com.zoffl.android.bot.ui.main.MainViewModel
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.android.bot.ui.settings.appinformation.AppInformationViewModel
import com.zoffl.android.bot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.android.bot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.android.bot.ui.settings.providerauth.ProviderAuthViewModel
import com.zoffl.android.bot.ui.settings.providerselection.ProviderSelectionViewModel
import com.zoffl.android.bot.ui.settings.searchengine.SearchEngineViewModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.map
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

fun mockAppAnalytics(): AppAnalytics = mockk {
    coEvery { log(any()) } returns Result.Success(Unit)
    coEvery { logOnce(any()) } returns Result.Success(Unit)
    coEvery { setCollectionEnabled(any()) } returns Result.Success(Unit)
}

fun mockCrashReporter(): CrashReporter = mockk {
    coEvery { record(any(), any()) } returns Result.Success(Unit)
    coEvery { setCollectionEnabled(any()) } returns Result.Success(Unit)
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
    every { setChatOpen(any(), any(), any()) } returns Unit
}

fun fixtureMain(projects: StateFlow<ProjectsState>, readiness: SetupReadiness, permissions: AppPermissions = mockPermissions()) =
    MainViewModel(mockProjects(MutableStateFlow(ProjectChatsState(projects.value))), readiness, PermissionGrantWorkflow(permissions, mockDispatchers()))

fun mockSchedules(
    state: StateFlow<ScheduleState> = MutableStateFlow(ScheduleState.Ready()),
    load: suspend () -> Result<List<ScheduledTask>, String> = { Result.Success(emptyList()) },
): ScheduleTasks = mockk {
    every { this@mockk.state } returns state
    coEvery { tasks() } coAnswers { load() }
    coEvery { cancel(any()) } returns Result.Success(Unit)
    coEvery { delete(any()) } returns Result.Success(Unit)
}

fun mockTelemetrySettings(
    state: StateFlow<TelemetrySettingsState> = MutableStateFlow(TelemetrySettingsState.Loaded(enabled = true)),
): TelemetrySettings = mockk {
    every { this@mockk.state } returns state
    coEvery { load() } returns Result.Success(Unit)
    coEvery { setEnabled(any()) } returns Result.Success(Unit)
}

fun fixtureHome(
    providers: ProviderModelsClient,
    device: StateFlow<DeviceState>,
    settings: BackupSettings,
    schedules: ScheduleTasks = mockSchedules(),
    telemetry: TelemetrySettings = mockTelemetrySettings(),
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
    ProjectBackup(settings, lock, sessions, archive, sftp, mockDispatchers(), mockCrashReporter()),
    schedules,
    telemetry,
    mockAppAnalytics(),
)

fun fixtureDevice(
    device: StateFlow<DeviceState>,
    virtualScreen: StateFlow<VirtualScreenSettingsState> = MutableStateFlow(VirtualScreenSettingsState.Loaded(alwaysOn = false)),
) = DeviceControlViewModel(mockDeviceControl(device), mockVirtualScreenSettings(virtualScreen))

fun mockVirtualScreenSettings(
    state: StateFlow<VirtualScreenSettingsState> = MutableStateFlow(VirtualScreenSettingsState.Loaded(alwaysOn = false)),
): VirtualScreenSettings = mockk {
    every { this@mockk.state } returns state
    coEvery { ensureLoaded() } returns Result.Success(Unit)
    coEvery { setAlwaysOn(any()) } returns Result.Success(Unit)
}

fun mockAdbAuthorizationTimeout(state: StateFlow<AdbAuthorizationTimeoutState> = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = true))): AdbAuthorizationTimeout = mockk {
    every { this@mockk.state } returns state
    every { startObserving() } just Runs
    coEvery { refresh() } answers { Result.Success(state.value.disabled) }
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
    linkLauncher: AndroidLinkLauncher,
    clipboard: AndroidClipboard,
    providerId: String,
    method: String,
    savedState: SavedStateHandle = SavedStateHandle(),
) = ProviderAuthViewModel(session, authentication, linkLauncher, clipboard, savedState.apply { set("provider", providerId); set("method", method) })

fun fixtureProviderSelection(session: ProviderModelsClient) = ProviderSelectionViewModel(session)

fun fixtureSearchEngine(settings: StoredWebSearch, engineId: String, adding: Boolean) = SearchEngineViewModel(settings, SavedStateHandle(mapOf("engine-id" to engineId, "adding" to adding)), mockAppAnalytics())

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
    previewSurface: PreviewSurfaceGateway = PreviewSurfaceGateway(),
    linkLauncher: AndroidLinkLauncher = mockk(relaxed = true),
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
    return ChatViewModel(saved, projects, dictation, attachmentStore, virtualScreenPreview, linkLauncher, mockAppAnalytics(), mockCrashReporter())
}

fun mockConversation(state: StateFlow<ProjectSessionState>, actions: ProjectSession): ProjectSession {
    every { actions.state } returns state
    return actions
}
