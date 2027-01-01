package com.zoffl.android.bot

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.di.deviceModule
import com.zoffl.android.bot.di.sharedModule
import com.zoffl.android.bot.di.viewModelModule
import com.zoffl.android.bot.fixtures.fixtureReadiness
import com.zoffl.android.bot.fixtures.fixtureSearchCatalogue
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockDeviceControl
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.backup.BackupArtifact
import com.zoffl.android.bot.gateway.backup.BackupSftp
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.di.ChatImageLoader
import com.zoffl.android.bot.gateway.monitor.AndroidAppVersion
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.gateway.monitor.DiskReading
import com.zoffl.android.bot.gateway.monitor.DiskSnapshot
import com.zoffl.android.bot.gateway.monitor.MonitorSnapshot
import com.zoffl.android.bot.gateway.monitor.ProjectDiskSnapshot
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.search.SearchConfiguration
import com.zoffl.android.bot.gateway.search.SearchSettingsStore
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.gateway.settings.normalized
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.search.searchEngineIds
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSetupState
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.stateful.settings.backupConnectionOf
import com.zoffl.android.bot.ui.App
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.chat.LocalChatImageLoader
import com.zoffl.android.bot.ui.rememberAppBackStack
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.koin.androidContext
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module

fun interface ProviderLogin {
    suspend operator fun invoke(provider: String, method: String): Result<ProviderCatalog, String>
}

fun interface AuthResponse {
    operator fun invoke(value: String): Result<Unit, String>
}

class TestAppActions(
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
    val projectDisk: suspend (String) -> Result<ProjectDiskSnapshot, String>,
    val scheduledTasks: suspend () -> Result<List<ScheduledTask>, String>,
    val cancelScheduledTask: (suspend (String) -> Result<Unit, String>)?,
    val deleteScheduledTask: (suspend (String) -> Result<Unit, String>)?,
    val tick: suspend () -> Unit,
    val saveCredential: suspend (CredentialKind, String) -> Result<Unit, String>,
    val removeCredential: suspend () -> Result<Unit, String>,
)

class TestAppDependencies(val service: TestComponents, initial: TestAppActions, context: Context, fixtureSearch: StoredWebSearch?) : ViewModel() {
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
        every { setChatOpen(any(), any(), any()) } returns Unit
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
        coEvery { initialize() } just runs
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
        coEvery { cancel(any()) } coAnswers {
            val id = firstArg<String>()
            val result = actions.cancelScheduledTask?.invoke(id) ?: Result.Success(Unit)
            if (result is Result.Success) {
                val current = scheduleState.value
                if (current is ScheduleState.Ready) {
                    val task = current.tasks[id]
                    if (task != null) {
                        val updated = task.copy(
                            status = "cancelled",
                            nextRunAt = null,
                            lastRun = task.lastRun?.let {
                                if (it.status == "running") it.copy(status = "cancelled") else it
                            },
                        )
                        scheduleState.value = current.copy(tasks = current.tasks + (id to updated))
                    }
                }
            }
            result
        }
        coEvery { delete(any()) } coAnswers {
            val id = firstArg<String>()
            val result = actions.deleteScheduledTask?.invoke(id) ?: Result.Success(Unit)
            if (result is Result.Success) {
                val current = scheduleState.value
                if (current is ScheduleState.Ready) {
                    scheduleState.value = current.copy(tasks = current.tasks - id)
                }
            }
            result
        }
        coEvery { deleteForDirectory(any()) } returns Result.Success(Unit)
    }
    val store = mockk<ProjectStore> {
        coEvery { sessionIdsForCwd(any()) } returns Result.Success(emptyList())
        coEvery { sessionIdsForCwd(any()) } returns Result.Success(emptyList())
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
        is Readiness.Partial -> (initialSearch.state as? SearchSetupState.NeedsDefault)?.settings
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
    private fun appAnalytics(): AppAnalytics = mockAppAnalytics()
    private fun appVersion() = mockk<AndroidAppVersion> { coEvery { read() } coAnswers { service.state.value.appVersion?.let { Result.Success(it) } ?: Result.Failure("Unavailable") } }
    val module = module {
        singleOf(::appAnalytics)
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

@Composable
fun TestApp(
    onSend: (String) -> Unit,
    components: TestComponents,
    providerAuth: ProviderAuthState = ProviderAuthState.Idle,
    search: StoredWebSearch? = null,
    loadProviders: suspend () -> Result<ProviderCatalog, String> = {
        Result.Success(when (val provider = components.providers.value) {
            is Readiness.Ready -> provider.state.catalog
            is Readiness.Partial -> (provider.state as? ProviderSetupState.NeedsDefault)?.catalog ?: ProviderCatalog()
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
    loadProjectDisk: suspend (String) -> Result<ProjectDiskSnapshot, String> = {
        Result.Success(ProjectDiskSnapshot(DiskReading.Used(0L), DiskReading.Used(0L), DiskReading.Used(0L)))
    },
    loadScheduledTasks: suspend () -> Result<List<ScheduledTask>, String> = { Result.Success(emptyList()) },
    cancelScheduledTask: (suspend (String) -> Result<Unit, String>)? = null,
    deleteScheduledTask: (suspend (String) -> Result<Unit, String>)? = null,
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
        loadProjectDisk, loadScheduledTasks, cancelScheduledTask, deleteScheduledTask, awaitMonitorTick, saveScreenCredential, removeScreenCredential)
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
                is Readiness.Partial -> (state.state as? ProviderSetupState.NeedsDefault)?.catalog?.let { components.publishCatalog(it) }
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
