package com.zoffl.mybot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.backup.BackupTransfer
import com.zoffl.mybot.chat.ChatProjects
import com.zoffl.mybot.chat.SendChatImages
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.SystemMonitor
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.settings.*
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.ChatNavigationRequest
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.ModelReadiness
import com.zoffl.mybot.ui.adb.PairingStatus
import com.zoffl.mybot.chat.ChatActions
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

internal fun interface ProviderLogin {
    suspend operator fun invoke(provider: String, method: String): ProviderCatalog
}

internal fun interface AuthResponse {
    operator fun invoke(promptId: String, value: String)
}

private class TestAppActions(
    val load: suspend () -> ProviderCatalog,
    val query: (suspend (ProviderQuery) -> ProviderCatalog)?,
    val refresh: (suspend () -> ProviderCatalog)?,
    val cancelRefresh: () -> Unit,
    val release: () -> Unit,
    val login: ProviderLogin,
    val setDefault: suspend (ModelRef) -> ProviderCatalog,
    val respond: AuthResponse,
    val cancelAuth: () -> Unit,
    val select: suspend (String?) -> Unit,
    val clear: suspend () -> Unit,
    val create: CreateProject,
    val send: (String) -> Unit,
    val sendImages: SendChatImages?,
    val loadOlder: () -> Unit,
    val loadBackup: suspend () -> BackupConnection,
    val saveBackup: suspend (BackupConnection) -> Unit,
    val backup: suspend () -> String,
    val monitor: suspend () -> MonitorSnapshot,
    val disk: suspend () -> DiskSnapshot,
    val tick: suspend () -> Unit,
    val saveCredential: suspend (ScreenCredentialDraft) -> Unit,
    val removeCredential: suspend () -> Unit,
)

private class TestAppDependencies(val service: AppStateService, initial: TestAppActions, context: android.content.Context) : ViewModel() {
    var actions = initial
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val authentication = MutableStateFlow(ProviderAuthState())
    val providers = ProviderSessions { TestProviderSession(this, scope) }
    val chats = object : ChatProjects {
        private var selectedProjectId: String? = null
        private var openSessionId = service.state.value.chat.sessionId ?: "open-chat"
        override val state = MutableStateFlow(service.state.value.chat)
        private fun snapshot(app: com.zoffl.mybot.ui.AppState) = app.chat.copy(
            sessionId = app.projects.projects.find { it.id == selectedProjectId }?.sessionId ?: app.chat.sessionId ?: "open-chat")
        init { scope.launch { service.state.collect { state.value = snapshot(it) } } }
        override suspend fun select(projectId: String?) {
            actions.select(projectId)
            selectedProjectId = projectId
            val sessionId = if (projectId == null) openSessionId else service.state.first {
                it.projects.projects.any { project -> project.id == projectId }
            }.projects.projects.first { it.id == projectId }.sessionId
            service.update { it.copy(chat = it.chat.copy(sessionId = sessionId)) }
            state.value = snapshot(service.state.value)
        }
        override suspend fun clear() {
            val previousSession = state.value.sessionId
            actions.clear()
            val updated = service.state.first { snapshot(it).sessionId != previousSession }
            state.value = snapshot(updated)
            if (selectedProjectId == null) openSessionId = checkNotNull(state.value.sessionId)
        }
    }
    val credentials = object : ScreenCredentialSettings {
        override val status = service.state.map { it.credentialStatus }.stateIn(scope, SharingStarted.Eagerly, service.state.value.credentialStatus)
        override suspend fun save(draft: ScreenCredentialDraft) { actions.saveCredential(draft) }
        override suspend fun remove() { actions.removeCredential() }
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
    val adb = AdbSetupViewModel(SavedStateHandle(), service, MutableStateFlow(false), MutableStateFlow(PairingStatus(""))).also {
        it.bind(AdbSetupActions({ emptyList() }, {}, { true }, {}))
    }
    private fun appState() = service
    private fun providerSessions() = providers
    private fun chatProjects(): ChatProjects = chats
    private fun credentialSettings(): ScreenCredentialSettings = credentials
    private fun backupSettings(): BackupConnectionStore = backup
    private fun systemMonitor(): SystemMonitor = monitor
    private fun backupTransfer() = BackupTransfer { actions.backup() }
    private fun projectCreator() = CreateProject { name, folder -> actions.create(name, folder) }
    private fun chatActions() = ChatActions({ actions.send(it) }, SendChatImages { text, images ->
        actions.sendImages?.invoke(text, images) ?: run { actions.send(text); true }
    }, { actions.loadOlder() })
    val module = module {
        singleOf(::appState)
        singleOf(::providerSessions)
        singleOf(::chatProjects)
        singleOf(::credentialSettings)
        singleOf(::backupSettings)
        singleOf(::systemMonitor)
        singleOf(::backupTransfer)
        singleOf(::projectCreator)
        singleOf(::chatActions)
    }
    val container = koinApplication { androidContext(context); modules(com.zoffl.mybot.di.sharedModule(koin), com.zoffl.mybot.di.deviceModule(), module) }
    override fun onCleared() { providers.close(); scope.cancel(); container.close() }
}

private class TestProviderSession(private val dependencies: TestAppDependencies, scope: CoroutineScope) : ProviderSession {
    override val catalog = MutableStateFlow<ProviderCatalog?>(null)
    override val auth = MutableStateFlow(dependencies.authentication.value)
    private var authenticating = false
    private var authenticationCanceled = false
    private var currentQuery: ProviderQuery? = null
    private val authObservation = scope.launch {
        dependencies.authentication.collect { value -> auth.value = if (authenticating) value.copy(running = true) else value }
    }
    override val failure = dependencies.service.state.map { it.providerFailure }.stateIn(scope, SharingStarted.Eagerly, dependencies.service.state.value.providerFailure)
    override val working = MutableStateFlow(false)
    private val observation = scope.launch {
        dependencies.service.state.map { it.providerCatalog }.collect { value -> if (value != null) catalog.value = value }
    }
    private suspend fun operation(action: suspend () -> ProviderCatalog): ProviderCatalog {
        working.value = true
        try { return action().also { catalog.value = it } }
        finally { working.value = false }
    }
    override fun setUiVisible(visible: Boolean) {}
    override suspend fun load() = operation { dependencies.actions.load() }
    override suspend fun query(query: ProviderQuery): ProviderCatalog {
        currentQuery = query
        return operation { dependencies.actions.query?.invoke(query) ?: catalog.value ?: dependencies.actions.load() }
    }
    override suspend fun refresh() = operation {
        dependencies.actions.refresh?.invoke()
            ?: currentQuery?.let { dependencies.actions.query?.invoke(it) }
            ?: catalog.value ?: dependencies.actions.load()
    }
    override fun cancelRefresh() = dependencies.actions.cancelRefresh()
    override fun cancelRequests() = dependencies.actions.release()
    override suspend fun setDefault(model: ModelRef) = operation { dependencies.actions.setDefault(model) }
    override suspend fun login(provider: String, method: String): ProviderCatalog {
        authenticating = true
        authenticationCanceled = false
        auth.value = auth.value.copy(running = true)
        try { return operation { dependencies.actions.login(provider, method) } }
        catch (cancelled: kotlinx.coroutines.CancellationException) { cancelAuth(); throw cancelled }
        finally { authenticating = false; auth.value = auth.value.copy(running = false) }
    }
    override fun respond(promptId: String, value: String) = dependencies.actions.respond(promptId, value)
    override fun cancelAuth() {
        if (!authenticationCanceled) { authenticationCanceled = true; dependencies.actions.cancelAuth() }
    }
    override fun close() { observation.cancel(); authObservation.cancel(); cancelRequests(); if (authenticating) cancelAuth() }
}

@Composable
internal fun TestApp(
    onSend: (String) -> Unit,
    appStateService: AppStateService,
    providerAuth: ProviderAuthState = ProviderAuthState(),
    loadProviders: suspend () -> ProviderCatalog = { appStateService.state.value.providerCatalog ?: ProviderCatalog() },
    queryProviders: (suspend (ProviderQuery) -> ProviderCatalog)? = null,
    refreshProviders: (suspend () -> ProviderCatalog)? = null,
    cancelProviderRefresh: () -> Unit = {},
    releaseProviders: () -> Unit = {},
    loginProvider: ProviderLogin = ProviderLogin { _, _ -> error("No authentication fixture.") },
    setDefaultModel: suspend (ModelRef) -> ProviderCatalog = { model -> loadProviders().copy(defaultModel = model) },
    respondToAuth: AuthResponse = AuthResponse { _, _ -> },
    cancelAuth: () -> Unit = {},
    onSelectProject: suspend (String?) -> Unit = {},
    onCreateProject: CreateProject = CreateProject { _, _ -> error("No creation fixture.") },
    onClearProject: suspend () -> Unit = {},
    loadBackup: suspend () -> BackupConnection = { BackupConnection() },
    saveBackup: suspend (BackupConnection) -> Unit = { error("No backup saver fixture.") },
    onBackup: suspend () -> String = { error("No backup transfer fixture.") },
    loadMonitor: suspend () -> MonitorSnapshot = { MonitorSnapshot() },
    awaitMonitorTick: suspend () -> Unit = { awaitCancellation() },
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    saveScreenCredential: suspend (ScreenCredentialDraft) -> Unit = { error("No screen credential saver fixture.") },
    removeScreenCredential: suspend () -> Unit = { error("No screen credential remover fixture.") },
    onLoadOlder: () -> Unit = {},
    onSendImages: SendChatImages? = null,
    navigationRequest: Destination? = null,
    onNavigationRequestHandled: () -> Unit = {},
    chatRequest: ChatNavigationRequest? = null,
    onChatRequestHandled: (String) -> Unit = {},
) {
    val actions = TestAppActions(loadProviders, queryProviders, refreshProviders, cancelProviderRefresh, releaseProviders,
        loginProvider, setDefaultModel, respondToAuth, cancelAuth, onSelectProject, onClearProject, onCreateProject,
        onSend, onSendImages, onLoadOlder, loadBackup, saveBackup, onBackup, loadMonitor, loadDiskUsage, awaitMonitorTick,
        saveScreenCredential, removeScreenCredential)
    val context = LocalContext.current
    val dependencies = viewModel<TestAppDependencies> { TestAppDependencies(appStateService, actions, context.applicationContext) }
    SideEffect { dependencies.actions = actions; dependencies.authentication.value = providerAuth }
    LaunchedEffect(dependencies) {
        if (appStateService.state.value.modelReadiness == ModelReadiness.Loading) {
            try { appStateService.publishCatalog(dependencies.actions.load()) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) { appStateService.update { it.copy(providerFailure = error.message) } }
        }
    }
    KoinIsolatedContext(dependencies.container) {
        com.zoffl.mybot.ui.App(navigationRequest, onNavigationRequestHandled, chatRequest, onChatRequestHandled, dependencies.adb)
    }
}
