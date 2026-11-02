package com.zoffl.mybot.fixtures

import com.zoffl.mybot.stateful.readiness.Readiness
import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.gateway.backup.BackupTransfer
import com.zoffl.mybot.gateway.chat.ChatImages
import com.zoffl.mybot.gateway.chat.ChatImagePreviews
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceBackend
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.monitor.AppVersion
import com.zoffl.mybot.gateway.monitor.SystemMonitor
import com.zoffl.mybot.gateway.settings.BackupConnectionStore
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.gateway.settings.ProviderInteraction
import com.zoffl.mybot.service.device.DeviceSocketServer
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatActions
import com.zoffl.mybot.stateful.chat.ChatConversation
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.AdbSetup
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbPairingState
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.ProjectRepository
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.search.WebSearch
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ProviderSession
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentialSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.ui.chat.ChatImageViewModel
import com.zoffl.mybot.ui.chat.ChatRoute
import com.zoffl.mybot.ui.chat.ChatRouteRegistry
import com.zoffl.mybot.ui.chat.ChatRouteState
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.DictationSession
import com.zoffl.mybot.ui.chat.DictationSessions
import com.zoffl.mybot.gateway.speech.MicrophonePermission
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

class DeviceFixture(override val state: StateFlow<DeviceState>) : DeviceControl {
    override fun initialize(context: Context, deviceBackend: DeviceAdbBackend) = error("Unexpected device initialization")
    override fun configure(server: DeviceSocketServer) = error("Unexpected device configuration")
    override fun start(context: Context): Result<File, String> = error("Unexpected device start")
    override fun register(policy: DisplayPolicy): String = error("Unexpected device registration")
    override fun displayPolicy(owner: String): Result<DisplayPolicy, DeviceError> = error("Unexpected device policy")
    override fun resume(owner: String, policy: DisplayPolicy?) = error("Unexpected device resume")
    override fun finish(owner: String): Job = error("Unexpected device finish")
    override fun unregister(owner: String): Job = error("Unexpected device unregister")
    override fun stop() = error("Unexpected device stop")
    override fun attach(service: DeviceBackend) = error("Unexpected device attach")
    override fun detach(service: DeviceBackend) = error("Unexpected device detach")
    override suspend fun scheduledIntent(args: JsonObject, beforeLaunch: suspend () -> Result<Unit, DeviceError>): Result<Unit, DeviceError> = error("Unexpected device intent")
    override suspend fun execute(request: DeviceRequest): Result<JsonElement, DeviceError> = error("Unexpected device request")
}

class SearchFixture(override val state: StateFlow<SearchState>, private val load: suspend () -> Result<Unit, String> = { Result.Success(Unit) }) : WebSearch {
    override suspend fun load() = load.invoke()
    override suspend fun loadCatalogue(): Result<Unit, String> = error("Unexpected catalogue load")
    override suspend fun readApiKey(id: String): Result<String, String> = error("Unexpected key read")
    override suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, String> = error("Unexpected search save")
    override suspend fun deleteEngine(id: String): Result<Unit, String> = error("Unexpected search deletion")
    override suspend fun search(args: JsonObject): Result<JsonElement, DeviceError> = error("Unexpected search")
}

class ProviderFixture(override val state: StateFlow<ProviderState>) : ProviderSession {
    override suspend fun load(): Result<Unit, String> = error("Unexpected provider load")
    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = error("Unexpected provider query")
    override suspend fun refresh(): Result<Unit, String> = error("Unexpected provider refresh")
    override suspend fun setDefault(model: ModelRef): Result<Unit, String> = error("Unexpected provider default")
    override suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String> = error("Unexpected sign in")
}

class CredentialFixture(override val state: StateFlow<CredentialStatus>) : ScreenCredentialSettings {
    override suspend fun save(draft: ScreenCredentialDraft): Result<Unit, String> = error("Unexpected credential save")
    override suspend fun remove(): Result<Unit, String> = error("Unexpected credential removal")
}

fun fixtureReadiness(providers: StateFlow<ProviderState>, device: StateFlow<DeviceState>, credentials: StateFlow<CredentialStatus>, search: StateFlow<SearchState>, dispatcher: CoroutineDispatcher): SetupReadiness =
    SetupReadiness(ProviderFixture(providers), DeviceFixture(device), CredentialFixture(credentials), SearchFixture(search), dispatcher)

class ProjectsFixture(override val state: StateFlow<ProjectChatsState>, private val conversation: (String) -> Result<ChatConversation, String> = { Result.Failure("No fixture conversation") }) : ChatProjects {
    override fun context(id: String) = conversation(id)
    override suspend fun select(projectId: String?): Result<Unit, String> = error("Unexpected project selection")
}

class RepositoryFixture(override val state: StateFlow<ProjectsState>) : ProjectRepository {
    override fun create(name: String, folder: String): Result<Project, String> = error("Unexpected project creation")
    override fun project(id: String): Result<Project, String> = error("Unexpected project lookup")
    override fun checkDirectory(project: Project): Result<Unit, String> = error("Unexpected directory check")
    override fun sessionIds(project: Project): Result<Set<String>, String> = error("Unexpected session lookup")
    override fun remove(project: Project): Result<Unit, String> = error("Unexpected project removal")
    override fun select(id: String?): Result<SessionLocation, String> = error("Unexpected project selection")
    override fun forDirectory(cwd: String): Result<SessionLocation, String> = error("Unexpected directory lookup")
}

fun fixtureMain(projects: StateFlow<ProjectsState>, readiness: SetupReadiness, settings: WebSearch) =
    MainViewModel(RepositoryFixture(projects), readiness, settings)

fun fixtureHome(providers: ProviderSession, device: StateFlow<DeviceState>, sessions: StateFlow<ProjectChatsState>, settings: BackupConnectionStore, backup: BackupTransfer) =
    SettingsHomeViewModel(providers, DeviceFixture(device), ProjectsFixture(sessions), settings, backup)

fun fixtureDevice(device: StateFlow<DeviceState>) = DeviceControlViewModel(DeviceFixture(device))

fun fixtureAdb(savedState: SavedStateHandle, device: StateFlow<DeviceState>, setup: StateFlow<AdbSetupState>, pairing: StateFlow<PairingStatus>): AdbSetupViewModel {
    val owner = object : AdbSetup {
        override val state = setup
        override fun start(context: Context) = error("Unexpected ADB start")
        override fun enableAutoConnect(generation: Long): Result<Unit, String> = error("Unexpected auto connect")
        override suspend fun pair(pairingPort: Int, code: String): Result<Unit, String> = error("Unexpected pairing")
        override suspend fun connect(port: Int): Result<Unit, String> = error("Unexpected connect")
        override suspend fun disconnect(): Result<Unit, String> = error("Unexpected disconnect")
    }
    val statuses = AdbPairingState()
    statuses.update(pairing.value)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val pairingJob = scope.launchPairing(pairing, statuses)
    check(pairingJob.isActive)
    return AdbSetupViewModel(savedState, DeviceFixture(device), owner, statuses)
}

private fun CoroutineScope.launchPairing(pairing: StateFlow<PairingStatus>, owner: AdbPairingState) = launch { pairing.collect { owner.update(it) } }

fun fixtureInformation(appVersion: String?, monitor: SystemMonitor, operationScope: CoroutineScope? = null) =
    AppInformationViewModel(AppVersion { appVersion }, monitor, operationScope)

fun fixtureProviderAuth(session: ProviderSession, interaction: ProviderInteraction, providerId: String, method: String, observationScope: CoroutineScope? = null, savedState: SavedStateHandle = SavedStateHandle()) =
    ProviderAuthViewModel(session, interaction, observationScope, savedState.apply { set("provider", providerId); set("method", method) })

fun fixtureProviderSelection(session: ProviderSession, method: String) = ProviderSelectionViewModel(session, SavedStateHandle(mapOf("method" to method)))

fun fixtureSearchEngine(settings: WebSearch, engineId: String, adding: Boolean) = SearchEngineViewModel(settings, SavedStateHandle(mapOf("engine-id" to engineId, "adding" to adding)))

fun fixtureImage(load: suspend () -> Result<Bitmap, String>): ChatImageViewModel {
    val reader = object : ChatImagePreviews {
        override suspend fun preview(image: ChatImage) = load()
        override suspend fun fullSize(image: ChatImage) = load()
    }
    return ChatImageViewModel(reader, SavedStateHandle(mapOf("image-path" to "fixture", "mime-type" to "image/png")))
}

fun fixtureChat(saved: SavedStateHandle, sessionId: String?, sessions: StateFlow<ProjectChatsState>, readiness: SetupReadiness, projectId: String? = null, actions: ChatActions,
    chat: Result<StateFlow<ProjectSessionState>, String>, route: Result<StateFlow<ChatRouteState>, String>, dictation: DictationSession, hasMicrophonePermission: () -> Boolean,
    importAttachment: suspend (String, Uri) -> Result<ChatImage, String>): ChatViewModel {
    val projects = ProjectsFixture(sessions) { when (chat) {
        is Result.Failure -> chat
        is Result.Success -> Result.Success(ConversationFixture(chat.value, actions))
    } }
    val routes = ChatRouteRegistry()
    if (route is Result.Success) routes.create("fixture", CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)) {
        object : ChatRoute { override val state = route.value; override fun resume() = Unit }
    }.resume()
    val images = object : ChatImages {
        override suspend fun import(sessionId: String, uri: Uri) = importAttachment(sessionId, uri)
        override fun importFile(sessionId: String, source: File): Result<ChatImage, String> = error("Unexpected file import")
    }
    return ChatViewModel(saved.apply { set("session-id", sessionId ?: "fixture"); set("project-id", projectId); set("route-id", "fixture") }, projects, readiness, routes, DictationSessions { dictation }, MicrophonePermission(hasMicrophonePermission), images)
}

fun fixtureRoute(readiness: SetupReadiness, projectId: String?, sessions: ChatProjects, loadSearch: suspend () -> Result<Unit, String>, savedState: SavedStateHandle = SavedStateHandle(), routes: ChatRouteRegistry) =
    ChatRouteViewModel(readiness, sessions, SearchFixture(MutableStateFlow(Readiness.Loading), loadSearch), savedState.apply { set("project-id", projectId) }, routes)

class ConversationFixture(override val state: StateFlow<ProjectSessionState>, private val actions: ChatActions) : ChatConversation {
    override suspend fun send(prompt: ChatPrompt) = actions.send(prompt)
    override fun acceptsImages() = actions.acceptsImages()
    override suspend fun loadOlder() = actions.loadOlder()
}
