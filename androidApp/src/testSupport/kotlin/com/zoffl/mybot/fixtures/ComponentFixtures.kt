package com.zoffl.mybot.fixtures

import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.permissions.AppPermissionState
import com.zoffl.mybot.stateful.readiness.Readiness
import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery
import io.mockk.just
import io.mockk.Runs
import android.net.Uri
import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.gateway.backup.ProjectBackup
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.gateway.chat.CachedChatImagePreviews
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.settings.BackupSettings
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.stateful.chat.ChatConversation
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbPairingState
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.ui.chat.ChatImageViewModel
import com.zoffl.mybot.ui.chat.DefaultChatRoute
import com.zoffl.mybot.ui.chat.ChatRouteRegistry
import com.zoffl.mybot.ui.chat.ChatRouteState
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

fun mockProjects(state: StateFlow<ProjectChatsState>, conversation: (String) -> Result<ChatConversation, String> = { Result.Failure("No fixture conversation") }): ProjectChats = mockk {
    every { this@mockk.state } returns state
    every { context(any()) } answers { conversation(firstArg()) }
}

fun mockProjectRepository(state: StateFlow<ProjectsState>): StoredProjectRepository = mockk {
    every { this@mockk.state } returns state
}

fun fixtureMain(projects: StateFlow<ProjectsState>, readiness: SetupReadiness, settings: StoredWebSearch, permissions: AppPermissions = mockPermissions()) =
    MainViewModel(mockProjectRepository(projects), readiness, settings, permissions)

fun fixtureHome(providers: ProviderModelsClient, device: StateFlow<DeviceState>, sessions: StateFlow<ProjectChatsState>, settings: BackupSettings, backup: ProjectBackup) =
    SettingsHomeViewModel(providers, mockDeviceControl(device), mockProjects(sessions), settings, backup)

fun fixtureDevice(device: StateFlow<DeviceState>) = DeviceControlViewModel(mockDeviceControl(device))

fun fixtureAdb(savedState: SavedStateHandle, device: StateFlow<DeviceState>, setup: StateFlow<AdbSetupState>, pairing: StateFlow<PairingStatus>): AdbSetupViewModel {
    val owner = mockk<AndroidAdbSetup> {
        every { state } returns setup
    }
    val statuses = AdbPairingState()
    val initialStatus = pairing.value
    statuses.update { initialStatus }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val pairingJob = scope.launchPairing(pairing, statuses)
    check(pairingJob.isActive)
    return AdbSetupViewModel(savedState, mockDeviceControl(device), owner, statuses)
}

private fun CoroutineScope.launchPairing(pairing: StateFlow<PairingStatus>, owner: AdbPairingState) = launch { pairing.collect { status -> owner.update { status } } }

fun fixtureInformation(appVersion: String?, monitor: DeviceSystemMonitor, operationScope: CoroutineScope? = null) =
    AppInformationViewModel(mockk<AndroidAppVersion> { every { read() } returns appVersion }, monitor, operationScope)

fun fixtureProviderAuth(session: ProviderModelsClient, interaction: AndroidProviderInteraction, providerId: String, method: String, observationScope: CoroutineScope? = null, savedState: SavedStateHandle = SavedStateHandle()) =
    ProviderAuthViewModel(session, interaction, observationScope, savedState.apply { set("provider", providerId); set("method", method) })

fun fixtureProviderSelection(session: ProviderModelsClient, method: String) = ProviderSelectionViewModel(session, SavedStateHandle(mapOf("method" to method)))

fun fixtureSearchEngine(settings: StoredWebSearch, engineId: String, adding: Boolean) = SearchEngineViewModel(settings, SavedStateHandle(mapOf("engine-id" to engineId, "adding" to adding)))

fun fixtureImage(load: suspend () -> Result<Bitmap, String>): ChatImageViewModel {
    val reader = mockk<CachedChatImagePreviews> {
        coEvery { preview(any()) } coAnswers { load() }
        coEvery { fullSize(any()) } coAnswers { load() }
    }
    return ChatImageViewModel(reader, SavedStateHandle(mapOf("image-path" to "fixture", "mime-type" to "image/png")))
}

fun fixtureChat(saved: SavedStateHandle, sessionId: String?, sessions: StateFlow<ProjectChatsState>, readiness: SetupReadiness, projectId: String? = null, actions: ChatConversation,
    chat: Result<StateFlow<ProjectSessionState>, String>, route: Result<StateFlow<ChatRouteState>, String>, dictation: DictationSession, hasMicrophonePermission: () -> Boolean,
    importAttachment: suspend (String, Uri) -> Result<ChatImage, String>): ChatViewModel {
    val projects = mockProjects(sessions) { when (chat) {
        is Result.Failure -> chat
        is Result.Success -> Result.Success(mockConversation(chat.value, actions))
    } }
    val routes = ChatRouteRegistry()
    if (route is Result.Success) routes.create("fixture", CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)) {
        mockk<DefaultChatRoute> { every { state } returns route.value; every { resume() } just Runs }
    }.resume()
    val images = mockk<StoredChatImages> {
        coEvery { import(any(), any()) } coAnswers { importAttachment(firstArg(), secondArg()) }
    }
    return ChatViewModel(saved.apply { set("session-id", sessionId ?: "fixture"); set("project-id", projectId); set("route-id", "fixture") }, projects, readiness, routes, mockk<DictationSessions> { every { create() } returns dictation }, mockk<AndroidMicrophonePermission> { every { granted() } answers { hasMicrophonePermission() } }, images)
}

fun fixtureRoute(readiness: SetupReadiness, projectId: String?, sessions: ProjectChats, loadSearch: suspend () -> Result<Unit, String>, savedState: SavedStateHandle = SavedStateHandle(), routes: ChatRouteRegistry) =
    ChatRouteViewModel(readiness, sessions, mockSearch(MutableStateFlow(Readiness.Loading), loadSearch), savedState.apply { set("project-id", projectId) }, routes)

fun mockConversation(state: StateFlow<ProjectSessionState>, actions: ChatConversation): ChatConversation = actions.apply {
    every { this@apply.state } returns state
}
