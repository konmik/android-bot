package com.zoffl.mybot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import org.koin.compose.koinInject
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.SendChatImages
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.ui.projects.NewProjectDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.zoffl.mybot.ui.main.MainScreen
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.DiskSnapshot
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import com.zoffl.mybot.ui.settings.SettingsScreen
import com.zoffl.mybot.ui.settings.SettingsPage
import com.zoffl.mybot.ui.theme.systemColorScheme
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.AuthResponse
import com.zoffl.mybot.settings.ModelSelection
import com.zoffl.mybot.settings.ProviderLogin
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic

fun interface BackNavigationHandler {
    @Composable
    operator fun invoke(enabled: Boolean, onBack: () -> Unit)
}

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
    onSend: (String) -> Unit,
    loadProviders: suspend () -> ProviderCatalog = { error("Provider settings are unavailable.") },
    queryProviders: (suspend (com.zoffl.mybot.settings.ProviderQuery) -> ProviderCatalog)? = null,
    refreshProviders: (suspend () -> ProviderCatalog)? = null,
    cancelProviderRefresh: () -> Unit = {},
    releaseProviders: () -> Unit = {},
    loginProvider: ProviderLogin = ProviderLogin { _, _ -> error("Provider authentication is unavailable.") },
    setDefaultModel: suspend (ModelRef) -> ProviderCatalog = { error("Provider settings are unavailable.") },
    selectModel: ModelSelection = ModelSelection { _, _ -> error("Model selection is unavailable.") },
    respondToAuth: AuthResponse = AuthResponse { _, _ -> },
    cancelAuth: () -> Unit = {},
    backHandler: BackNavigationHandler = BackNavigationHandler { _, _ -> },
    onSelectProject: suspend (String?) -> Unit = {},
    onCreateProject: CreateProject = CreateProject { _, _ -> error("Project creation is unavailable.") },
    onClearProject: suspend () -> Unit = {},
    loadBackup: suspend () -> BackupConnection = { error("Backup settings are unavailable.") },
    saveBackup: suspend (BackupConnection) -> Unit = { error("Backup settings are unavailable.") },
    onBackup: suspend () -> String = { error("Backup is unavailable.") },
    loadMonitor: suspend () -> MonitorSnapshot = { MonitorSnapshot() },
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    onDeviceControlSettings: () -> Unit = {},
    saveScreenCredential: suspend (com.zoffl.mybot.settings.ScreenCredentialDraft) -> Unit = { error("Screen credential settings are unavailable.") },
    removeScreenCredential: suspend () -> Unit = { error("Screen credential settings are unavailable.") },
    onLoadOlder: () -> Unit = {},
    onSendImages: SendChatImages? = null,
    chatRequest: ChatNavigationRequest? = null,
    onChatRequestHandled: (String) -> Unit = {},
    appStateService: AppStateService = koinInject(),
) {
    val appState by appStateService.state.collectAsState()
    val state = appState.chat
    val projects = appState.projects
    val notice = appState.notice
    val saving = appState.settingsSaving
    val changingProject = appState.changingProject
    val modelReadiness = appState.modelReadiness
    val backStack = rememberNavBackStack(navigationStateConfiguration, Destination.Main)
    val scope = rememberCoroutineScope()
    val savedState = rememberSaveableStateHolder()
    var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.Home) }
    var newProject by rememberSaveable { mutableStateOf(false) }
    var projectError by remember { mutableStateOf<String?>(null) }
    val readiness = appState.readiness
    val currentReadiness by rememberUpdatedState(readiness)
    var projectChangeJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    suspend fun updateCatalog(action: suspend () -> ProviderCatalog): ProviderCatalog {
        val updated = action()
        currentCoroutineContext().ensureActive()
        appStateService.showCatalog(updated)
        return updated
    }
    LaunchedEffect(modelReadiness) {
        if (modelReadiness == ModelReadiness.Loading) {
            try {
                val loaded = loadProviders()
                currentCoroutineContext().ensureActive()
                if (appStateService.state.value.modelReadiness == ModelReadiness.Loading) appStateService.publishCatalog(loaded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (appStateService.state.value.modelReadiness == ModelReadiness.Loading) appStateService.update { it.copy(notice = error.message ?: "Could not load provider settings.") }
            }
        }
    }
    fun changeProject(action: suspend () -> Destination.Chat) {
        if (appStateService.state.value.changingProject || !currentReadiness.ready) return
        appStateService.update { it.copy(changingProject = true) }
        projectChangeJob = scope.launch {
            try {
                if (!currentReadiness.ready) return@launch
                val destination = action()
                currentCoroutineContext().ensureActive()
                if (!currentReadiness.ready) return@launch
                newProject = false
                projectError = null
                appStateService.update { it.copy(notice = null) }
                if (backStack.last() != destination) backStack.add(destination)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (newProject) projectError = error.message ?: "Could not create the project."
                else appStateService.update { it.copy(notice = error.message ?: "Could not open the project.") }
            } finally {
                appStateService.update { it.copy(changingProject = false) }
            }
        }
    }
    LaunchedEffect(chatRequest, readiness.ready) {
        val request = chatRequest ?: return@LaunchedEffect
        if (!currentReadiness.ready) return@LaunchedEffect
        appStateService.state.first { !it.changingProject }
        if (!currentReadiness.ready) return@LaunchedEffect
        appStateService.update { it.copy(changingProject = true) }
        try {
            onSelectProject(request.projectId)
            currentCoroutineContext().ensureActive()
            if (!currentReadiness.ready) return@LaunchedEffect
            newProject = false
            projectError = null
            appStateService.update { it.copy(notice = null) }
            appStateService.update { it.copy(settingsSaving = false) }
            backStack.clear()
            backStack.add(Destination.Main)
            backStack.add(Destination.Chat(request.projectId))
            onChatRequestHandled(request.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            appStateService.update { it.copy(settingsSaving = false) }
            backStack.clear()
            backStack.add(Destination.Main)
            appStateService.update { it.copy(notice = error.message ?: "Could not open the project.") }
            onChatRequestHandled(request.id)
        } finally {
            appStateService.update { it.copy(changingProject = false) }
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
                    appStateService = appStateService,
                    onOpenChat = { changeProject { onSelectProject(null); Destination.Chat() } },
                    onSelectProject = { id -> changeProject { onSelectProject(id); Destination.Chat(id) } },
                    onNewProject = { if (currentReadiness.ready) { projectError = null; newProject = true } },
                    onOpenSettings = {
                        appStateService.update { it.copy(settingsCatalog = null) }
                        appStateService.update { it.copy(notice = null) }
                        settingsPage = SettingsPage.Home
                        appStateService.update { it.copy(settingsSaving = true) }
                        backStack.add(Destination.Settings)
                    },
                    onDeviceControlSettings = onDeviceControlSettings,
                    onModelSettings = {
                        appStateService.update { it.copy(settingsCatalog = null) }
                        appStateService.update { it.copy(notice = null) }
                        settingsPage = SettingsPage.Providers
                        appStateService.update { it.copy(settingsSaving = true) }
                        backStack.add(Destination.Settings)
                    },
                    onScreenCredentialSettings = {
                        appStateService.update { it.copy(notice = null) }
                        settingsPage = SettingsPage.ScreenCredential
                        appStateService.update { it.copy(settingsSaving = true) }
                        backStack.add(Destination.Settings)
                    },
                )
            }
            entry<Destination.Chat> { destination ->
                val project = projects.projects.find { it.id == destination.projectId }
                if (readiness.ready && (destination.projectId == null || project != null)) {
                    savedState.SaveableStateProvider(destination.projectId ?: "chat") {
                        com.zoffl.mybot.ui.chat.ChatRoute(
                            appStateService = appStateService, projectId = destination.projectId,
                            onSend = { if (currentReadiness.ready) onSend(it) }, onBack = back,
                            onSendImages = onSendImages?.let { send -> SendChatImages { prompt, images -> currentReadiness.ready && send(prompt, images) } },
                            onLoadOlder = { if (currentReadiness.ready) onLoadOlder() },
                            onClear = { changeProject { onClearProject(); destination } })
                    }
                }
            }
            entry<Destination.Settings>(metadata = settingsTransitions) {
                SettingsScreen(
                    appStateService = appStateService,
                    page = settingsPage,
                    onPageChange = { settingsPage = it },
                    onDeviceControlSettings = onDeviceControlSettings,
                    saveScreenCredential = saveScreenCredential,
                    removeScreenCredential = removeScreenCredential,
                    loadProviders = { updateCatalog(loadProviders) },
                    queryProviders = queryProviders?.let { query -> { request -> updateCatalog { query(request) } } },
                    refreshProviders = refreshProviders?.let { refresh -> { updateCatalog(refresh) } },
                    cancelProviderRefresh = cancelProviderRefresh,
                    releaseProviders = { appStateService.update { it.copy(settingsCatalog = null) }; releaseProviders() },
                    loginProvider = { provider, method -> updateCatalog { loginProvider(provider, method) } },
                    setDefaultModel = { model -> updateCatalog { setDefaultModel(model) } },
                    respondToAuth = respondToAuth,
                    cancelAuth = cancelAuth,
                    onBack = back,
                    onBackup = onBackup,
                    loadBackup = loadBackup,
                    saveBackup = saveBackup,
                    loadMonitor = loadMonitor,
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

