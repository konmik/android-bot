package com.zoffl.mybot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import com.zoffl.mybot.ui.settings.settingsTransitionMetadata
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.ui.projects.NewProjectDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.zoffl.mybot.ui.chat.BotChatScreen
import com.zoffl.mybot.ui.main.MainScreen
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.DiskSnapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import com.zoffl.mybot.ui.settings.SettingsScreen
import com.zoffl.mybot.ui.settings.SettingsPage
import com.zoffl.mybot.ui.theme.systemColorScheme
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlinx.serialization.modules.subclass

private enum class ModelReadiness { Loading, Unavailable, Ready }

private val ProviderCatalog.modelReadiness: ModelReadiness
    get() = if (authenticatedDefaultModel != null) ModelReadiness.Ready else ModelReadiness.Unavailable

private val navigationStateConfiguration = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(Destination.Main::class, Destination.Main.serializer())
            subclass(Destination.Chat::class, Destination.Chat.serializer())
            subclass(Destination.Settings::class, Destination.Settings.serializer())
        }
    }
}

@Composable
fun App(
    state: ChatState,
    onSend: (String) -> Unit,
    loadProviders: suspend () -> ProviderCatalog = { error("Provider settings are unavailable.") },
    queryProviders: (suspend (com.zoffl.mybot.settings.ProviderQuery) -> ProviderCatalog)? = null,
    refreshProviders: (suspend () -> ProviderCatalog)? = null,
    providerCatalog: ProviderCatalog? = null,
    providerFailure: String? = null,
    cancelProviderRefresh: () -> Unit = {},
    releaseProviders: () -> Unit = {},
    loginProvider: suspend (String, String) -> ProviderCatalog = { _, _ -> error("Provider authentication is unavailable.") },
    setDefaultModel: suspend (ModelRef) -> ProviderCatalog = { error("Provider settings are unavailable.") },
    selectModel: suspend (ModelRef, Boolean) -> Unit = { _, _ -> error("Model selection is unavailable.") },
    providerAuth: ProviderAuthState = ProviderAuthState(),
    respondToAuth: (String, String) -> Unit = { _, _ -> },
    cancelAuth: () -> Unit = {},
    backHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
    projects: ProjectsState = ProjectsState(),
    onSelectProject: suspend (String?) -> Unit = {},
    onCreateProject: suspend (String, String) -> String = { _, _ -> error("Project creation is unavailable.") },
    onClearProject: suspend () -> Unit = {},
    loadBackup: suspend () -> BackupConnection = { error("Backup settings are unavailable.") },
    saveBackup: suspend (BackupConnection) -> Unit = { error("Backup settings are unavailable.") },
    onBackup: suspend () -> String = { error("Backup is unavailable.") },
    appName: String = "Assistant",
    loadMonitor: suspend () -> MonitorSnapshot = { MonitorSnapshot() },
    appVersion: String? = null,
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    deviceControlConnected: Boolean = false,
    onDeviceControlSettings: () -> Unit = {},
    credentialStatus: com.zoffl.mybot.settings.CredentialStatus = com.zoffl.mybot.settings.CredentialStatus.Missing,
    saveScreenCredential: suspend (com.zoffl.mybot.settings.ScreenCredentialDraft) -> Unit = { error("Screen credential settings are unavailable.") },
    removeScreenCredential: suspend () -> Unit = { error("Screen credential settings are unavailable.") },
    onLoadOlder: () -> Unit = {},
    onSendImages: ((String, List<ChatImage>) -> Boolean)? = null,
    chatRequest: ChatNavigationRequest? = null,
    onChatRequestHandled: (String) -> Unit = {},
    scheduledRuns: Map<String, List<com.zoffl.mybot.chat.ScheduledRun>> = emptyMap(),
    loadRunTranscript: suspend (com.zoffl.mybot.chat.ScheduledRun, Long?) -> com.zoffl.mybot.chat.TranscriptPage = { _, _ -> error("Saved transcripts are unavailable.") },
) {
    val backStack = rememberNavBackStack(navigationStateConfiguration, Destination.Main)
    val scope = rememberCoroutineScope()
    val savedState = rememberSaveableStateHolder()
    var notice by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.Home) }
    var newProject by rememberSaveable { mutableStateOf(false) }
    var projectError by remember { mutableStateOf<String?>(null) }
    var changingProject by remember { mutableStateOf(false) }
    var catalog by remember { mutableStateOf<ProviderCatalog?>(null) }
    var modelReadiness by remember { mutableStateOf(providerCatalog?.modelReadiness ?: ModelReadiness.Loading) }
    val readiness = setupReadiness(modelReadiness == ModelReadiness.Ready && providerFailure == null, deviceControlConnected, credentialStatus)
    val currentReadiness by rememberUpdatedState(readiness)
    var projectChangeJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    suspend fun updateCatalog(action: suspend () -> ProviderCatalog): ProviderCatalog {
        val updated = action()
        currentCoroutineContext().ensureActive()
        catalog = updated
        modelReadiness = updated.modelReadiness
        return updated
    }
    LaunchedEffect(providerCatalog) {
        providerCatalog?.let {
            if (catalog != null) catalog = it
            modelReadiness = it.modelReadiness
        }
    }
    LaunchedEffect(Unit) {
        if (modelReadiness == ModelReadiness.Loading) {
            try {
                val loaded = loadProviders()
                currentCoroutineContext().ensureActive()
                if (modelReadiness == ModelReadiness.Loading) modelReadiness = loaded.modelReadiness
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (modelReadiness == ModelReadiness.Loading) notice = error.message ?: "Could not load provider settings."
            }
        }
    }
    fun changeProject(action: suspend () -> Destination.Chat) {
        if (changingProject || !currentReadiness.ready) return
        changingProject = true
        projectChangeJob = scope.launch {
            try {
                if (!currentReadiness.ready) return@launch
                val destination = action()
                currentCoroutineContext().ensureActive()
                if (!currentReadiness.ready) return@launch
                newProject = false
                projectError = null
                notice = null
                if (backStack.last() != destination) backStack.add(destination)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (newProject) projectError = error.message ?: "Could not create the project."
                else notice = error.message ?: "Could not open the project."
            } finally {
                changingProject = false
            }
        }
    }
    LaunchedEffect(chatRequest, readiness.ready) {
        val request = chatRequest ?: return@LaunchedEffect
        if (!currentReadiness.ready) return@LaunchedEffect
        snapshotFlow { changingProject }.first { !it }
        if (!currentReadiness.ready) return@LaunchedEffect
        changingProject = true
        try {
            onSelectProject(request.projectId)
            currentCoroutineContext().ensureActive()
            if (!currentReadiness.ready) return@LaunchedEffect
            newProject = false
            projectError = null
            notice = null
            saving = false
            backStack.clear()
            backStack.add(Destination.Main)
            backStack.add(Destination.Chat(request.projectId))
            onChatRequestHandled(request.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            saving = false
            backStack.clear()
            backStack.add(Destination.Main)
            notice = error.message ?: "Could not open the project."
            onChatRequestHandled(request.id)
        } finally {
            changingProject = false
        }
    }
    LaunchedEffect(readiness.ready, backStack.last(), state.phase, notice) {
        if (!readiness.ready) {
            projectChangeJob?.cancel()
            newProject = false
        }
        val destination = backStack.last()
        if (destination is Destination.Chat) {
            if (!readiness.ready) {
                backStack.clear()
                backStack.add(Destination.Main)
            } else if (state.phase == ChatPhase.NotStarted) {
                changeProject { onSelectProject(destination.projectId); destination }
            }
        }
    }
    val back = {
        if (!saving && backStack.last() == Destination.Settings && settingsPage.parent != null) settingsPage = settingsPage.parent!!
        else if (!saving && backStack.size > 1) backStack.removeAt(backStack.lastIndex)
        Unit
    }
    backHandler(backStack.size > 1, back)
    MaterialTheme(colorScheme = systemColorScheme()) {
        val settingsTransitions = settingsTransitionMetadata(LocalLayoutDirection.current)
        NavDisplay(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer),
            backStack = backStack, onBack = back, entryProvider = entryProvider {
            entry<Destination.Main> {
                MainScreen(
                    projects = projects,
                    onOpenChat = { changeProject { onSelectProject(null); Destination.Chat() } },
                    onSelectProject = { id -> changeProject { onSelectProject(id); Destination.Chat(id) } },
                    onNewProject = { if (currentReadiness.ready) { projectError = null; newProject = true } },
                    onOpenSettings = {
                        catalog = null
                        notice = null
                        settingsPage = SettingsPage.Home
                        saving = true
                        backStack.add(Destination.Settings)
                    },
                    enabled = !changingProject,
                    notice = notice,
                    appName = appName,
                    readiness = readiness,
                    onDeviceControlSettings = onDeviceControlSettings,
                    onModelSettings = {
                        catalog = null
                        notice = null
                        settingsPage = SettingsPage.Providers
                        saving = true
                        backStack.add(Destination.Settings)
                    },
                    onScreenCredentialSettings = {
                        notice = null
                        settingsPage = SettingsPage.ScreenCredential
                        saving = true
                        backStack.add(Destination.Settings)
                    },
                )
            }
            entry<Destination.Chat> { destination ->
                val project = projects.projects.find { it.id == destination.projectId }
                if (readiness.ready && (destination.projectId == null || project != null)) {
                    savedState.SaveableStateProvider(destination.projectId ?: "chat") {
                        BotChatScreen(state, project?.let { scheduledRuns["/projects/${it.folder}"] }.orEmpty(), loadRunTranscript,
                            { if (currentReadiness.ready) onSend(it) }, onBack = back, notice = notice,
                            onSendImages = onSendImages?.let { send -> { prompt, images -> currentReadiness.ready && send(prompt, images) } },
                            onLoadOlder = { if (currentReadiness.ready) onLoadOlder() },
                            projectName = project?.name, sessionId = project?.sessionId ?: state.sessionId,
                            onClear = { changeProject { onClearProject(); destination } }, changingProject = changingProject, appName = appName)
                    }
                }
            }
            entry<Destination.Settings>(metadata = settingsTransitions) {
                SettingsScreen(
                    page = settingsPage,
                    onPageChange = { settingsPage = it },
                    deviceControlConnected = deviceControlConnected,
                    onDeviceControlSettings = onDeviceControlSettings,
                    credentialStatus = credentialStatus,
                    saveScreenCredential = saveScreenCredential,
                    removeScreenCredential = removeScreenCredential,
                    loadProviders = { updateCatalog(loadProviders) },
                    queryProviders = queryProviders?.let { query -> { request -> updateCatalog { query(request) } } },
                    refreshProviders = refreshProviders?.let { refresh -> { updateCatalog(refresh) } },
                    providerCatalog = catalog,
                    providerFailure = providerFailure,
                    cancelProviderRefresh = cancelProviderRefresh,
                    releaseProviders = { catalog = null; releaseProviders() },
                    loginProvider = { provider, method -> updateCatalog { loginProvider(provider, method) } },
                    setDefaultModel = { model -> updateCatalog { setDefaultModel(model) } },
                    providerAuth = providerAuth,
                    respondToAuth = respondToAuth,
                    cancelAuth = cancelAuth,
                    onSaving = { saving = it },
                    onBack = back,
                    onBackup = onBackup,
                    actionsRunning = state.phase == ChatPhase.Starting || state.phase == ChatPhase.Responding,
                    loadBackup = loadBackup,
                    saveBackup = saveBackup,
                    loadMonitor = loadMonitor,
                    appVersion = appVersion,
                    loadDiskUsage = loadDiskUsage,
                )
            }
        })
        if (newProject && readiness.ready) NewProjectDialog(
            saving = changingProject,
            error = projectError,
            onDismiss = { newProject = false },
            onCreate = { name, folder -> changeProject { Destination.Chat(onCreateProject(name, folder)) } },
        )
    }
}

