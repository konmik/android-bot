package com.zoffl.mybot

import com.zoffl.mybot.stateful.readiness.SetupReadiness
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.collectLatest

import com.zoffl.mybot.stateful.device.AdbSetupState

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.gateway.backup.BackupTransfer
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistryState
import com.zoffl.mybot.gateway.chat.ChatImages
import com.zoffl.mybot.stateful.chat.SendChatImages
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.SystemMonitor
import com.zoffl.mybot.stateful.projects.CreateProject
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.zoffl.mybot.ui.ChatNavigationRequest
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.chat.ChatActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupActions
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf
import org.koin.android.ext.koin.androidContext
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.viewModelModule
import kotlinx.coroutines.CancellationException
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.WebSearch
import com.zoffl.mybot.stateful.search.SearchConfiguration
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.ui.main.MainViewModel
import com.zoffl.mybot.ui.projects.NewProjectViewModel
import com.zoffl.mybot.ui.chat.ChatRouteRegistry
import com.zoffl.mybot.ui.chat.ChatRouteViewModel
import com.zoffl.mybot.ui.chat.ChatViewModel
import com.zoffl.mybot.ui.chat.ChatComposerLaunch
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialViewModel
import com.zoffl.mybot.ui.settings.appinformation.AppInformationViewModel
import org.koin.core.module.dsl.viewModel
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.encodeToJsonElement
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupConnectionStore
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.AuthenticationInteraction
import com.zoffl.mybot.stateful.settings.ProviderSession
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.ScreenCredentialDraft
import com.zoffl.mybot.stateful.settings.ScreenCredentialSettings

fun interface ProviderLogin {
    suspend operator fun invoke(provider: String, method: String): Result<ProviderCatalog, String>
}

fun interface AuthResponse {
    operator fun invoke(promptId: String, value: String): Result<Unit, String>
}

private class TestAppActions(
    val load: suspend () -> Result<ProviderCatalog, String>,
    val query: (suspend (ProviderQuery) -> Result<ProviderCatalog, String>)?,
    val refresh: (suspend () -> Result<ProviderCatalog, String>)?,
    val cancelRefresh: () -> Unit,
    val login: ProviderLogin,
    val setDefault: suspend (ModelRef) -> Result<ProviderCatalog, String>,
    val respond: AuthResponse,
    val cancelAuth: () -> Unit,
    val select: suspend (String?) -> Result<Unit, String>,
    val clear: suspend () -> Result<Unit, String>,
    val create: CreateProject,
    val send: (String) -> Unit,
    val sendImages: SendChatImages?,
    val loadOlder: () -> Unit,
    val loadBackup: suspend () -> Result<BackupConnection, String>,
    val saveBackup: suspend (BackupConnection) -> Result<Unit, String>,
    val backup: suspend () -> Result<String, String>,
    val monitor: suspend () -> MonitorSnapshot,
    val disk: suspend () -> DiskSnapshot,
    val tick: suspend () -> Unit,
    val saveCredential: suspend (ScreenCredentialDraft) -> Result<Unit, String>,
    val removeCredential: suspend () -> Result<Unit, String>,
)

private class TestAppDependencies(val service: TestComponents, initial: TestAppActions, context: Context, fixtureSearch: WebSearch?) : ViewModel() {
    var actions = initial
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val authentication = MutableStateFlow(ProviderAuthState())
    val providers = TestProviderSession(this, scope)
    val chats = object : ChatProjects {
        private var selectedProjectId: String? = null
        private var openSessionId = service.state.value.chat.sessionId ?: "open-chat"
        override val state = MutableStateFlow(ProjectSessionRegistryState(chat = service.state.value.chat, projects = service.state.value.projects))
        private fun snapshot(app: TestComponentState) = ProjectSessionRegistryState(
            chat = app.chat.copy(sessionId = app.projects.projects.find { it.id == selectedProjectId }?.sessionId ?: app.chat.sessionId ?: "open-chat"),
            projects = app.projects,
        )
        init { scope.launch { service.state.collect { state.value = snapshot(it) } } }
        override suspend fun select(projectId: String?): Result<Unit, String> {
            actions.select(projectId).handleFailure { return Result.Failure(it) }
            selectedProjectId = projectId
            val sessionId = if (projectId == null) openSessionId else service.state.first {
                it.projects.projects.any { project -> project.id == projectId }
            }.projects.projects.first { it.id == projectId }.sessionId
            service.update { it.copy(chat = it.chat.copy(sessionId = sessionId)) }
            state.value = snapshot(service.state.value)
            return Result.Success(Unit)
        }
        override suspend fun clear(): Result<Unit, String> {
            val previousSession = state.value.chat.sessionId
            actions.clear().handleFailure { return Result.Failure(it) }
            val updated = service.state.first { snapshot(it).chat.sessionId != previousSession }
            state.value = snapshot(updated)
            if (selectedProjectId == null) openSessionId = state.value.chat.sessionId!!
            return Result.Success(Unit)
        }
    }
    val credentials = object : ScreenCredentialSettings {
        override val state = service.state.map { it.credentialStatus }.stateIn(scope, SharingStarted.Eagerly, service.state.value.credentialStatus)
        override suspend fun save(draft: ScreenCredentialDraft) = actions.saveCredential(draft)
        override suspend fun remove() = actions.removeCredential()
    }
    val backup = object : BackupConnectionStore {
        override suspend fun load() = actions.loadBackup()
        override suspend fun save(connection: BackupConnection) = actions.saveBackup(connection)
    }
    val monitor = object : SystemMonitor {
        override suspend fun ram() = actions.monitor()
        override suspend fun disk() = actions.disk()
        override suspend fun awaitTick() = actions.tick()
    }
    val adb = AdbSetupViewModel(SavedStateHandle(), service.device, MutableStateFlow(AdbSetupState()), MutableStateFlow(PairingStatus(""))).also {
        it.bind(AdbSetupActions({ emptyList() }, {}, { true }, {}))
    }
    private fun providerSessions(): ProviderSession = providers
    private fun chatProjects(): ChatProjects = chats
    private fun credentialSettings(): ScreenCredentialSettings = credentials
    private fun backupSettings(): BackupConnectionStore = backup
    private fun systemMonitor(): SystemMonitor = monitor
    private fun backupTransfer() = BackupTransfer { actions.backup() }
    private fun projectCreator() = CreateProject { name, folder -> actions.create(name, folder) }
    private fun chatActions() = ChatActions({ actions.send(it) }, SendChatImages { text, images ->
        actions.sendImages?.invoke(text, images) ?: run { actions.send(text); true }
    }, { actions.loadOlder() })
    private val searchDirectory = File(context.cacheDir, "search-fixture-${UUID.randomUUID()}").apply {
        mkdirs()
        when (val preferences = service.state.value.searchSettings) {
            is Readiness.Ready -> File(this, "search.json").writeText(appJson.encodeToString(SearchConfiguration(
                engines = preferences.state.settings.engines + preferences.state.defaultEngine,
                defaultEngine = preferences.state.defaultEngine,
            )))
            is Readiness.Partial -> preferences.state.settings?.let { settings ->
                File(this, "search.json").writeText(appJson.encodeToString(SearchConfiguration(engines = settings.engines)))
            }
            Readiness.Loading, Readiness.NotSetUp -> Unit
        }
    }
    val search = fixtureSearch ?: WebSearch(searchDirectory, Dispatchers.IO, { emptyMap() }) {
        Result.Success(appJson.encodeToJsonElement(emptyList<SearchEngine>()))
    }
    private fun webSearch() = search
    private fun setupReadiness() = SetupReadiness(providers.state, service.device, credentials.state, search.state, Dispatchers.Main.immediate)
    val module = module {
        singleOf(::webSearch)
        singleOf(::setupReadiness)
        singleOf(::providerSessions)
                singleOf(::chatProjects)
        singleOf(::credentialSettings)
        singleOf(::backupSettings)
        singleOf(::systemMonitor)
        singleOf(::backupTransfer)
        singleOf(::projectCreator)
        singleOf(::chatActions)
        viewModel { MainViewModel(service.projects, get(), search) }
        viewModel { NewProjectViewModel(get(), get(), projectCreator()) }
        viewModel { DeviceControlViewModel(service.device) }
        viewModel { SettingsHomeViewModel(providers, service.device, chats.state, backup, backupTransfer()) }
        viewModel { ScreenCredentialViewModel(credentials) }
        viewModel { AppInformationViewModel(service.state.value.appVersion, monitor) }
        viewModel { (destination: Destination.Chat) ->
            ChatRouteViewModel(get(), destination.projectId, chats, search::load, get(), get())
        }
        viewModel { (launch: ChatComposerLaunch) ->
            ChatViewModel(get(), launch.sessionId, chats.state, get(), launch.projectId, get(), Result.Success(service.chat(launch.sessionId)), get<ChatRouteRegistry>()[launch.routeId].map { it.state }, get(),
                { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }, get<ChatImages>()::import)
        }
    }
    val container = koinApplication { androidContext(context); modules(sharedModule(), deviceModule(), viewModelModule(), module) }
    override fun onCleared() { providers.close(); scope.cancel(); container.close() }
}

private class TestProviderSession(private val dependencies: TestAppDependencies, private val scope: CoroutineScope) : ProviderSession {
    override val state = MutableStateFlow(dependencies.service.providers.value)
    private var working = false
    private val observation = scope.launch {
        dependencies.service.providers.collect { value -> publishState(value) }
    }

    private fun publishState(value: ProviderState) {
        state.value = when (value) {
            is Readiness.Ready -> Readiness.Ready(value.state.copy(working = working))
            is Readiness.Partial -> Readiness.Partial(value.state.copy(working = working))
            Readiness.Loading -> Readiness.Loading
            Readiness.NotSetUp -> Readiness.NotSetUp
        }
    }

    private fun catalog(): ProviderCatalog? = when (val current = state.value) {
        is Readiness.Ready -> current.state.catalog
        is Readiness.Partial -> current.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }

    private suspend fun operation(publish: Boolean = true, action: suspend () -> Result<ProviderCatalog, String>): Result<ProviderCatalog, String> {
        working = true
        publishState(state.value)
        try {
            val result = action()
            currentCoroutineContext().ensureActive()
            if (publish) when (result) {
                is Result.Success -> publishState(fixtureProvider(result.value))
                is Result.Failure -> if (catalog() == null) publishState(Readiness.Partial(ProviderSetupState(error = result.error)))
            }
            return result
        } finally {
            working = false
            publishState(state.value)
        }
    }

    override suspend fun load(): Result<Unit, String> {
        if (catalog() != null) return Result.Success(Unit)
        val previous = dependencies.service.providers.value
        return operation {
            dependencies.actions.load().map { loaded ->
                if (dependencies.service.providers.value == previous) loaded else when (val current = dependencies.service.providers.value) {
                    is Readiness.Ready -> current.state.catalog
                    is Readiness.Partial -> current.state.catalog ?: loaded
                    Readiness.Loading, Readiness.NotSetUp -> loaded
                }
            }
        }.map { Unit }
    }

    override suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> =
        operation(publish = false) { dependencies.actions.query?.invoke(query) ?: catalog()?.let { Result.Success(it) } ?: dependencies.actions.load() }

    override suspend fun refresh(): Result<Unit, String> = operation {
        dependencies.actions.refresh?.invoke() ?: catalog()?.let { Result.Success(it) } ?: dependencies.actions.load()
    }.map { Unit }

    override suspend fun setDefault(model: ModelRef): Result<Unit, String> = operation { dependencies.actions.setDefault(model) }.map { Unit }

    override suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String> = coroutineScope {
        val observation = launch(start = CoroutineStart.UNDISPATCHED) {
            dependencies.authentication.collectLatest { current ->
                interaction.onStateChanged(current.copy(running = true))
                current.prompt?.let { prompt ->
                    while (true) {
                        when (val result = dependencies.actions.respond(prompt.id, interaction.requestAnswer(prompt))) {
                            is Result.Success -> break
                            is Result.Failure -> interaction.onStateChanged(current.copy(running = true, error = result.error))
                        }
                    }
                }
            }
        }
        val pending = scope.async { operation { dependencies.actions.login(provider, method) }.map { Unit } }
        try { pending.await() }
        catch (cancelled: CancellationException) { dependencies.actions.cancelAuth(); throw cancelled }
        finally { pending.cancel(); observation.cancel(); interaction.onStateChanged(ProviderAuthState()) }
    }
    fun close() { observation.cancel() }
}

@Composable
fun TestApp(
    onSend: (String) -> Unit,
    components: TestComponents,
    providerAuth: ProviderAuthState = ProviderAuthState(),
    search: WebSearch? = null,
    loadProviders: suspend () -> Result<ProviderCatalog, String> = {
        Result.Success(when (val provider = components.providers.value) {
            is Readiness.Ready -> provider.state.catalog
            is Readiness.Partial -> provider.state.catalog ?: ProviderCatalog()
            Readiness.Loading, Readiness.NotSetUp -> ProviderCatalog()
        })
    },
    queryProviders: (suspend (ProviderQuery) -> Result<ProviderCatalog, String>)? = null,
    refreshProviders: (suspend () -> Result<ProviderCatalog, String>)? = null,
    cancelProviderRefresh: () -> Unit = {},
    loginProvider: ProviderLogin = ProviderLogin { _, _ -> Result.Failure("No authentication fixture.") },
    setDefaultModel: suspend (ModelRef) -> Result<ProviderCatalog, String> = { model -> loadProviders().map { it.copy(defaultModel = model) } },
    respondToAuth: AuthResponse = AuthResponse { _, _ -> Result.Success(Unit) },
    cancelAuth: () -> Unit = {},
    onSelectProject: suspend (String?) -> Result<Unit, String> = { Result.Success(Unit) },
    onCreateProject: CreateProject = CreateProject { _, _ -> Result.Failure("No creation fixture.") },
    onClearProject: suspend () -> Result<Unit, String> = { Result.Success(Unit) },
    loadBackup: suspend () -> Result<BackupConnection, String> = { Result.Success(BackupConnection()) },
    saveBackup: suspend (BackupConnection) -> Result<Unit, String> = { Result.Failure("No backup saver fixture.") },
    onBackup: suspend () -> Result<String, String> = { Result.Failure("No backup transfer fixture.") },
    loadMonitor: suspend () -> MonitorSnapshot = { MonitorSnapshot() },
    awaitMonitorTick: suspend () -> Unit = { awaitCancellation() },
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    saveScreenCredential: suspend (ScreenCredentialDraft) -> Result<Unit, String> = { Result.Failure("No screen credential saver fixture.") },
    removeScreenCredential: suspend () -> Result<Unit, String> = { Result.Failure("No screen credential remover fixture.") },
    onLoadOlder: () -> Unit = {},
    onSendImages: SendChatImages? = null,
    navigationRequest: Destination? = null,
    onNavigationRequestHandled: () -> Unit = {},
    chatRequest: ChatNavigationRequest? = null,
    onChatRequestHandled: (String) -> Unit = {},
) {
    val actions = TestAppActions(loadProviders, queryProviders, refreshProviders, cancelProviderRefresh,
        loginProvider, setDefaultModel, respondToAuth, cancelAuth, onSelectProject, onClearProject, onCreateProject,
        onSend, onSendImages, onLoadOlder, loadBackup, saveBackup, onBackup, loadMonitor, loadDiskUsage, awaitMonitorTick,
        saveScreenCredential, removeScreenCredential)
    val context = LocalContext.current
    val dependencies = viewModel<TestAppDependencies> { TestAppDependencies(components, actions, context.applicationContext, search) }
    SideEffect { dependencies.actions = actions; dependencies.authentication.value = providerAuth }
    LaunchedEffect(dependencies) {
        if (components.providers.value == Readiness.Loading) {
            dependencies.providers.load().handleFailure { components.initializeProviders(Result.Failure(it)) }
        }
    }
    LaunchedEffect(dependencies) {
        dependencies.providers.state.collect { state ->
            when (state) {
                is Readiness.Ready -> components.publishCatalog(state.state.catalog)
                is Readiness.Partial -> state.state.catalog?.let { components.publishCatalog(it) }
                Readiness.Loading, Readiness.NotSetUp -> Unit
            }
        }
    }
    KoinIsolatedContext(dependencies.container) {
        App(navigationRequest, onNavigationRequestHandled, chatRequest, onChatRequestHandled, dependencies.adb)
    }
}
