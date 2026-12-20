package com.zoffl.mybot

import com.zoffl.mybot.fixtures.mockDispatchers

import com.zoffl.mybot.fixtures.fixtureSearchCatalogue

import android.app.Application

import io.mockk.Runs
import io.mockk.mockk
import io.mockk.every
import io.mockk.just
import io.mockk.coEvery
import org.koin.core.module.dsl.viewModel
import kotlinx.coroutines.flow.map
import com.zoffl.mybot.fixtures.fixtureReadiness
import com.zoffl.mybot.gateway.search.SearchConfiguration
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.searchEngineIds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.collectLatest

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupArtifact
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.ChatImageLoader
import com.zoffl.mybot.ui.chat.LocalChatImageLoader
import com.zoffl.mybot.stateful.chat.withData
import com.zoffl.mybot.gateway.monitor.DiskReading
import com.zoffl.mybot.gateway.monitor.DiskSnapshot
import com.zoffl.mybot.gateway.monitor.MonitorSnapshot
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.ScheduleState
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.rememberAppBackStack
import com.zoffl.mybot.stateful.chat.mockChatActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import com.zoffl.mybot.fixtures.mockConversation
import com.zoffl.mybot.fixtures.mockDeviceControl
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.gateway.monitor.AndroidAppVersion
import org.koin.core.module.dsl.singleOf
import org.koin.android.ext.koin.androidContext
import androidx.compose.ui.platform.LocalContext
import android.content.Context
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.viewModelModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.stateful.readiness.Readiness
import java.io.File
import java.util.UUID
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.CredentialKind
import com.zoffl.mybot.gateway.settings.normalized
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import com.zoffl.mybot.stateful.settings.backupConnectionOf
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.availableDefaultModel
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.stateful.chat.data

fun interface ProviderLogin {
    suspend operator fun invoke(provider: String, method: String): Result<ProviderCatalog, String>
}

fun interface AuthResponse {
    operator fun invoke(value: String): Result<Unit, String>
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
    val create: suspend (String, String) -> Result<String, String>,
    val deleteProject: suspend (String) -> Result<Unit, String>,
    val send: (String) -> Unit,
    val sendImages: (suspend (String, List<ChatImage>) -> Boolean)?,
    val stop: suspend () -> Boolean,
    val clear: suspend () -> Boolean,
    val loadOlder: () -> Unit,
    val loadBackup: suspend () -> Result<BackupConnection, String>,
    val saveBackup: suspend (BackupConnection) -> Result<Unit, String>,
    val backup: suspend () -> Result<Unit, String>,
    val monitor: suspend () -> MonitorSnapshot,
    val disk: suspend () -> DiskSnapshot,
    val projectDisk: suspend (String) -> Result<DiskReading, String>,
    val scheduledTasks: suspend () -> Result<List<ScheduledTask>, String>,
    val tick: suspend () -> Unit,
    val saveCredential: suspend (CredentialKind, String) -> Result<Unit, String>,
    val removeCredential: suspend () -> Result<Unit, String>,
)

private class TestAppDependencies(val service: TestComponents, initial: TestAppActions, context: Context, fixtureSearch: StoredWebSearch?) : ViewModel() {
    var actions = initial
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val authentication = MutableStateFlow<ProviderAuthState>(ProviderAuthState.Idle)
    private val providerScenario = ProviderScenario(this, scope)
    val providers = providerScenario.mock
    private fun providerAuthentication(): ProviderAuthentication = providerScenario.authMock
    private var selectedProjectFolder: String? = null
    private val chatState = MutableStateFlow(chatSnapshot(service.state.value))
    private fun chatSnapshot(app: TestComponentState): ProjectChatsState {
        val cwd = app.projects.projects.find { it.folder == selectedProjectFolder }?.let(::projectCwd) ?: app.chat.data.cwd ?: OPEN_CHAT_CWD
        val chat = app.chat.withData(app.chat.data.copy(cwd = cwd))
        val session = service.chat(cwd).value.copy(chat = chat)
        return ProjectChatsState(projects = app.projects, sessions = mapOf(cwd to session), chat = chat)
    }
    init { scope.launch { service.state.collect { chatState.value = chatSnapshot(it) } } }
    val chats = mockk<ProjectChats> {
        every { state } returns chatState
        every { rejectedPrompts } returns emptyFlow()
        coEvery { initialize() } returns Result.Success(Unit)
        coEvery { create(any(), any()) } coAnswers {
            val name = firstArg<String>()
            val folder = secondArg<String>()
            actions.create(name, folder).map { Project(name, it) }
        }
        coEvery { delete(any()) } coAnswers { actions.deleteProject(firstArg()) }
        coEvery { select(any()) } coAnswers {
            val projectFolder = firstArg<String?>()
            when (val result = actions.select(projectFolder)) {
                is Result.Failure -> result
                is Result.Success -> {
                    selectedProjectFolder = projectFolder
                    val cwd = if (projectFolder == null) OPEN_CHAT_CWD else projectCwd(service.state.first {
                        it.projects.projects.any { project -> project.folder == projectFolder }
                    }.projects.projects.first { it.folder == projectFolder })
                    service.update { it.copy(chat = it.chat.withData(it.chat.data.copy(cwd = cwd))) }
                    chatState.value = chatSnapshot(service.state.value)
                    Result.Success(cwd)
                }
            }
        }
        coEvery { send(any(), any()) } coAnswers { chatActions().send(secondArg()) }
        coEvery { steer(any(), any()) } coAnswers { chatActions().steer(secondArg()) }
        coEvery { stop(any()) } coAnswers { chatActions().stop() }
        coEvery { clear(any()) } coAnswers { chatActions().clear() }
        coEvery { loadOlder(any()) } coAnswers { chatActions().loadOlder() }
    }
    private val credentialState = service.state.map { it.credentialStatus }.stateIn(scope, SharingStarted.Eagerly, service.state.value.credentialStatus)
    val credentials = mockk<ScreenCredentials> {
        every { state } returns credentialState
        coEvery { save(any(), any()) } coAnswers { actions.saveCredential(firstArg(), secondArg()) }
        coEvery { remove() } coAnswers { actions.removeCredential() }
    }
    private var savedBackup: BackupConnection? = null
    val backupState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
    val backup = mockk<BackupSettings> {
        every { state } returns backupState
        coEvery { load() } coAnswers {
            val result = savedBackup?.let { Result.Success(it) } ?: actions.loadBackup()
            backupState.value = when (result) {
                is Result.Success -> BackupSettingsState.Loaded(result.value)
                is Result.Failure -> BackupSettingsState.Failed(backupConnectionOf(backupState.value), result.error)
            }
            result
        }
        coEvery { save(any()) } coAnswers {
            val connection = firstArg<BackupConnection>()
            actions.saveBackup(connection).also { result ->
                if (result is Result.Success) {
                    val normalized = connection.normalized()
                    savedBackup = normalized
                    backupState.value = BackupSettingsState.Loaded(normalized)
                }
            }
        }
    }
    val monitor = mockk<DeviceSystemMonitor> {
        every { observeRam(any<Boolean>()) } answers {
            val waitFirst = firstArg<Boolean>()
            flow {
                if (waitFirst) actions.tick()
                while (currentCoroutineContext().isActive) {
                    val snapshot = captureResult({ MonitorSnapshot() }) { actions.monitor() }.getOrElse { it }
                    currentCoroutineContext().ensureActive()
                    emit(Result.Success(snapshot))
                    actions.tick()
                }
            }
        }
        coEvery { disk() } coAnswers { Result.Success(actions.disk()) }
        coEvery { projectDisk(any()) } coAnswers { actions.projectDisk(firstArg()) }
    }
    private val scheduleState = MutableStateFlow<ScheduleState>(ScheduleState.Loading)
    val schedules = mockk<ScheduleTasks> {
        every { state } returns scheduleState
        coEvery { tasks() } coAnswers {
            actions.scheduledTasks().also { result ->
                scheduleState.value = when (result) {
                    is Result.Success -> ScheduleState.Ready(result.value.associateBy { it.id })
                    is Result.Failure -> ScheduleState.Failed(result.error)
                }
            }
        }
        coEvery { deleteForDirectory(any()) } returns Result.Success(Unit)
    }
    val store = mockk<ProjectStore> {
        coEvery { sessionIdForCwd(any()) } returns Result.Success(null)
        coEvery { ensureSessionIdForCwd(any()) } returns Result.Success("fixture-session")
    }
    private fun providerSessions(): ProviderModelsClient = providers
    private fun chatProjects(): ProjectChats = chats
    private fun projectStore(): ProjectStore = store
    private fun scheduleTasks(): ScheduleTasks = schedules
    private fun credentialSettings(): ScreenCredentials = credentials
    private fun backupSettings(): BackupSettings = backup
    private fun systemMonitor(): DeviceSystemMonitor = monitor
    private fun backupArchive() = mockk<BackupArchive> {
        var created = 0
        coEvery { create() } coAnswers { Result.Success(BackupArtifact("backup-${++created}.zip")) }
        coEvery { remove(any()) } returns Result.Success(Unit)
    }
    private fun backupSftp() = mockk<BackupSftp> { coEvery { upload(any(), any()) } coAnswers { actions.backup() } }
    private fun chatActions() = mockChatActions({ actions.send(it) }, { text, images ->
        actions.sendImages?.invoke(text, images) ?: run { actions.send(text); true }
    }, { actions.loadOlder() }, stop = { actions.stop() }, clear = { actions.clear() })
    private val initialSearch = service.state.value.searchSettings
    private val searchSettings = when (initialSearch) {
        is Readiness.Ready -> initialSearch.state.settings
        is Readiness.Partial -> initialSearch.state.settings
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    private val searchDirectory = File(context.cacheDir, "search-fixture-${UUID.randomUUID()}").apply { mkdirs() }
    private val searchStore = SearchSettingsStore(mockk<Application> { every { noBackupFilesDir } returns searchDirectory }, mockDispatchers(Dispatchers.Main.immediate)).apply {
        searchSettings?.let { settings ->
            val defaultEngine = (initialSearch as? Readiness.Ready)?.state?.defaultEngine
            val config = SearchConfiguration(engines = searchEngineIds(settings), defaultEngine = defaultEngine)
            runBlocking { write(config) }
        }
    }
    val search = fixtureSearch ?: StoredWebSearch(
        searchStore,
        fixtureSearchCatalogue(searchSettings?.providers.orEmpty()),
    mockDispatchers(),
    )
    private fun webSearch() = search
    private fun appPermissions() = service.permissions
    private fun setupReadiness() = fixtureReadiness(providers.state, service.device, credentials.state, search.state, Dispatchers.Main.immediate, service.permissions)
    private fun deviceControl(): AndroidDeviceControl = mockDeviceControl(service.device)
    private fun appVersion() = mockk<AndroidAppVersion> { coEvery { read() } coAnswers { service.state.value.appVersion?.let { Result.Success(it) } ?: Result.Failure("Unavailable") } }
    val module = module {
        singleOf(::deviceControl)
        singleOf(::appVersion)
        singleOf(::webSearch)
        singleOf(::appPermissions)
        singleOf(::setupReadiness)
        singleOf(::providerSessions)
        singleOf(::providerAuthentication)
        singleOf(::chatProjects)
        singleOf(::projectStore)
        singleOf(::scheduleTasks)
        singleOf(::credentialSettings)
        singleOf(::backupSettings)
        singleOf(::systemMonitor)
        singleOf(::backupArchive)
        singleOf(::backupSftp)
    }
    val container = koinApplication { androidContext(context); modules(sharedModule(), deviceModule(), viewModelModule(), module) }
    override fun onCleared() { scope.cancel(); container.close() }
}

private class ProviderScenario(private val dependencies: TestAppDependencies, private val scope: CoroutineScope) {
    val state = MutableStateFlow(dependencies.service.providers.value)
    val mock = mockk<ProviderModelsClient> {
        every { state } returns this@ProviderScenario.state
        coEvery { load() } coAnswers { this@ProviderScenario.load() }
        coEvery { query(any()) } coAnswers { this@ProviderScenario.query(firstArg()) }
        coEvery { refresh() } coAnswers { this@ProviderScenario.refresh() }
        coEvery { setDefault(any()) } coAnswers { this@ProviderScenario.setDefault(firstArg()) }
        coEvery { selectProviderDefault(any()) } coAnswers {
            val provider = firstArg<String>()
            val current = catalog()
            if (current?.availableDefaultModel()?.provider == provider) Result.Success(Unit)
            else {
                val model = current?.models?.firstOrNull { it.provider == provider }
                if (model == null) Result.Failure("This provider has no available models supporting images.")
                else this@ProviderScenario.setDefault(modelRefOf(model))
            }
        }
        coEvery { saveProvider(any()) } coAnswers { this@ProviderScenario.saveProvider(firstArg()) }
        coEvery { discardProvider(any()) } coAnswers { this@ProviderScenario.discardProvider(firstArg()) }
    }
    private val authState = MutableStateFlow<ProviderAuthState>(ProviderAuthState.Idle)
    val authMock = mockk<ProviderAuthentication> {
        every { state } returns authState
        coEvery { signIn(any(), any(), any(), any()) } coAnswers {
            this@ProviderScenario.signIn(firstArg(), secondArg(), thirdArg(), arg(3))
        }
        coEvery { previewPrompt(any(), any()) } coAnswers {
            this@ProviderScenario.previewPrompt(firstArg(), secondArg())
        }
        every { respond(any()) } answers {
            val result = dependencies.actions.respond(firstArg())
            if (result is Result.Failure) {
                (authState.value as? ProviderAuthState.Active)?.let { authState.value = it.copy(error = result.error) }
            }
            result
        }
        every { choose(any()) } answers {
            val optionId = firstArg<String>()
            val active = authState.value as? ProviderAuthState.Active
            val prompt = active?.prompt
            if (prompt != null && prompt.type == "select" && prompt.options.any { it.id == optionId }) {
                val result = dependencies.actions.respond(optionId)
                if (result is Result.Failure) authState.value = active.copy(error = result.error)
                result
            } else Result.Success(Unit)
        }
    }
    private var working = false
    private var providerDraft: Pair<String, ProviderCatalog>? = null
    private var pendingLoad: Deferred<Result<Unit, String>>? = null
    init { scope.launch { dependencies.service.providers.collect { value -> publishState(value) } } }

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

    private suspend fun load(): Result<Unit, String> {
        if (catalog() != null) return Result.Success(Unit)
        pendingLoad?.takeUnless { it.isCompleted }?.let { return it.await() }
        val previous = dependencies.service.providers.value
        val pending = scope.async(start = CoroutineStart.LAZY) {
            operation {
                dependencies.actions.load().map { loaded ->
                    if (dependencies.service.providers.value == previous) loaded else when (val current = dependencies.service.providers.value) {
                        is Readiness.Ready -> current.state.catalog
                        is Readiness.Partial -> current.state.catalog ?: loaded
                        Readiness.Loading, Readiness.NotSetUp -> loaded
                    }
                }
            }.map { Unit }
        }
        pendingLoad = pending
        return pending.await()
    }

    private suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> =
        operation(publish = false) { dependencies.actions.query?.invoke(query) ?: catalog()?.let { Result.Success(it) } ?: dependencies.actions.load() }

    private suspend fun refresh(): Result<Unit, String> = operation {
        dependencies.actions.refresh?.invoke() ?: catalog()?.let { Result.Success(it) } ?: dependencies.actions.load()
    }.map { Unit }

    private suspend fun setDefault(model: ModelRef): Result<Unit, String> = operation { dependencies.actions.setDefault(model) }.map { Unit }

    private suspend fun saveProvider(draftId: String): Result<Unit, String> = operation {
        val draft = providerDraft?.takeIf { it.first == draftId }
            ?: return@operation Result.Failure("No pending connection.")
        providerDraft = null
        Result.Success(draft.second)
    }.map { Unit }

    private suspend fun discardProvider(draftId: String): Result<Unit, String> = operation {
        val current = catalog() ?: ProviderCatalog()
        if (providerDraft?.first == draftId) providerDraft = null
        Result.Success(current.copy(connectedDraftId = current.connectedDraftId?.takeUnless { it == draftId }))
    }.map { Unit }

    private suspend fun previewPrompt(provider: String, method: String): Result<AuthPrompt?, String> = coroutineScope {
        val previewId = UUID.randomUUID().toString()
        val prompt = async(start = CoroutineStart.UNDISPATCHED) {
            authState.mapNotNull { auth -> (auth as? ProviderAuthState.Active)?.prompt }.first()
        }
        val attempt = async { signIn(provider, method, previewId, null) }
        val prepared = try {
            select {
                prompt.onAwait { Result.Success(it) }
                attempt.onAwait { it.map { null } }
            }
        } finally {
            prompt.cancel()
            withContext(NonCancellable) {
                attempt.cancelAndJoin()
                discardProvider(previewId)
            }
        }
        prepared
    }

    private suspend fun signIn(provider: String, method: String, draftId: String? = null, prepared: PreparedAuthAnswer? = null): Result<Unit, String> = coroutineScope {
        var pendingPrepared = prepared
        val observation = launch(start = CoroutineStart.UNDISPATCHED) {
            dependencies.authentication.collectLatest { current ->
                val active = current as? ProviderAuthState.Active ?: ProviderAuthState.Active()
                val incoming = active.prompt
                val expected = pendingPrepared
                if (incoming != null && expected != null) {
                    pendingPrepared = null
                    if (expected.prompt == incoming) {
                        val result = dependencies.actions.respond(expected.answer)
                        authState.value = active.copy(prompt = null, error = (result as? Result.Failure)?.error)
                        return@collectLatest
                    }
                }
                authState.value = active
            }
        }
        val pending = scope.async {
            operation {
                val current = catalog()
                dependencies.actions.login(provider, method).map { authenticated ->
                    currentCoroutineContext().ensureActive()
                    if (draftId == null) authenticated
                    else {
                        providerDraft = draftId to authenticated
                        (current ?: ProviderCatalog()).copy(connectedDraftId = draftId)
                    }
                }
            }.map { Unit }
        }
        try { pending.await() }
        catch (cancelled: CancellationException) { dependencies.actions.cancelAuth(); throw cancelled }
        finally { pending.cancel(); observation.cancel(); authState.value = ProviderAuthState.Idle }
    }
}

@Composable
fun TestApp(
    onSend: (String) -> Unit,
    components: TestComponents,
    providerAuth: ProviderAuthState = ProviderAuthState.Idle,
    search: StoredWebSearch? = null,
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
    respondToAuth: AuthResponse = AuthResponse { Result.Success(Unit) },
    cancelAuth: () -> Unit = {},
    onSelectProject: suspend (String?) -> Result<Unit, String> = { Result.Success(Unit) },
    onCreateProject: suspend (String, String) -> Result<String, String> = { _, _ -> Result.Failure("No creation fixture.") },
    onDeleteProject: suspend (String) -> Result<Unit, String> = { Result.Success(Unit) },
    loadBackup: suspend () -> Result<BackupConnection, String> = { Result.Success(BackupConnection()) },
    saveBackup: suspend (BackupConnection) -> Result<Unit, String> = { Result.Failure("No backup saver fixture.") },
    onBackup: suspend () -> Result<Unit, String> = { Result.Failure("No backup transfer fixture.") },
    loadMonitor: suspend () -> MonitorSnapshot = { MonitorSnapshot() },
    awaitMonitorTick: suspend () -> Unit = { awaitCancellation() },
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    loadProjectDisk: suspend (String) -> Result<DiskReading, String> = { Result.Success(DiskReading.Used(0L)) },
    loadScheduledTasks: suspend () -> Result<List<ScheduledTask>, String> = { Result.Success(emptyList()) },
    saveScreenCredential: suspend (CredentialKind, String) -> Result<Unit, String> = { _, _ -> Result.Failure("No screen credential saver fixture.") },
    removeScreenCredential: suspend () -> Result<Unit, String> = { Result.Failure("No screen credential remover fixture.") },
    onLoadOlder: () -> Unit = {},
    onSendImages: (suspend (String, List<ChatImage>) -> Boolean)? = null,
    onStop: suspend () -> Boolean = { false },
    onClear: suspend () -> Boolean = { false },
    initialDestination: Destination? = null,
    backStack: NavBackStack<NavKey> = rememberAppBackStack(initialDestination),
) {
    val actions = TestAppActions(loadProviders, queryProviders, refreshProviders, cancelProviderRefresh,
        loginProvider, setDefaultModel, respondToAuth, cancelAuth, onSelectProject, onCreateProject, onDeleteProject,
        onSend, onSendImages, onStop, onClear, onLoadOlder, loadBackup, saveBackup, onBackup, loadMonitor, loadDiskUsage,
        loadProjectDisk, loadScheduledTasks, awaitMonitorTick, saveScreenCredential, removeScreenCredential)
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
        CompositionLocalProvider(LocalChatImageLoader provides dependencies.container.koin.get<ChatImageLoader>().imageLoader()) {
            App(initialDestination, backStack)
        }
    }
}
