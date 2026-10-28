package com.zoffl.mybot.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import org.koin.compose.koinInject
import androidx.compose.runtime.Composable
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import com.zoffl.mybot.ui.settings.settingsTransitionMetadata
import androidx.navigation3.runtime.NavKey
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import androidx.savedstate.serialization.SavedStateConfiguration
import com.zoffl.mybot.chat.SendChatImages
import com.zoffl.mybot.projects.CreateProject
import com.zoffl.mybot.ui.projects.NewProjectDialog
import com.zoffl.mybot.ui.main.MainScreen
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.ui.settings.SettingsScreen
import com.zoffl.mybot.ui.settings.SettingsPage
import com.zoffl.mybot.ui.theme.systemColorScheme
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.AuthResponse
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
    val notice = appState.notice
    val changingProject = appState.changingProject
    val modelReadiness = appState.modelReadiness
    val backStack = rememberNavBackStack(navigationStateConfiguration, Destination.Main)
    val scope = rememberCoroutineScope()
    val savedState = rememberSaveableStateHolder()
    val model = viewModel<AppViewModel> { AppViewModel(createSavedStateHandle()) }
    val ui = model.state
    val settingsPage = ui.settingsPage
    val readiness = appState.readiness
    val currentReadiness by rememberUpdatedState(readiness)
    suspend fun updateCatalog(action: suspend () -> ProviderCatalog) = model.updateCatalog(appStateService, action)
    fun changeProject(action: suspend () -> Destination.Chat) {
        model.changeProject(scope, appStateService, action) { destination ->
            if (backStack.last() != destination) backStack.add(destination)
        }
    }
    LaunchedEffect(modelReadiness) { model.loadProviders(appStateService, loadProviders) }
    LaunchedEffect(chatRequest, readiness.ready) {
        val request = chatRequest ?: return@LaunchedEffect
        val destination = model.openChatRequest(appStateService, request, onSelectProject) ?: return@LaunchedEffect
        backStack.clear()
        backStack.add(Destination.Main)
        if (destination is Destination.Chat) backStack.add(destination)
        onChatRequestHandled(request.id)
    }
    LaunchedEffect(readiness.ready, backStack.last(), state.phase, notice) {
        model.reconcileDestination(backStack.last() as Destination, appStateService, scope, onSelectProject,
            onOpened = { destination -> if (backStack.last() != destination) backStack.add(destination) },
            onReset = { backStack.clear(); backStack.add(Destination.Main) })
    }
    val back = {
        if (!model.consumeBack(backStack.last() as Destination, appStateService) && backStack.size > 1) {
            backStack.removeAt(backStack.lastIndex)
        }
        Unit
    }
    backHandler(backStack.size > 1, back)
    MaterialTheme(colorScheme = systemColorScheme()) {
        val settingsTransitions = settingsTransitionMetadata(LocalLayoutDirection.current)
        NavDisplay(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer),
            backStack = backStack, onBack = back,
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
            entryProvider = entryProvider {
            entry<Destination.Main> {
                MainScreen(
                    appStateService = appStateService,
                    onOpenChat = { changeProject { onSelectProject(null); Destination.Chat() } },
                    onSelectProject = { id -> changeProject { onSelectProject(id); Destination.Chat(id) } },
                    onNewProject = { model.openNewProject(appStateService) },
                    onOpenSettings = {
                        model.openSettings(SettingsPage.Home, appStateService)
                        backStack.add(Destination.Settings)
                    },
                    onDeviceControlSettings = onDeviceControlSettings,
                    onModelSettings = {
                        model.openSettings(SettingsPage.Providers, appStateService)
                        backStack.add(Destination.Settings)
                    },
                    onScreenCredentialSettings = {
                        model.openSettings(SettingsPage.ScreenCredential, appStateService)
                        backStack.add(Destination.Settings)
                    },
                )
            }
            entry<Destination.Chat> { destination ->
                if (model.canDisplayChat(destination.projectId, appState)) {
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
                    onPageChange = model::changeSettingsPage,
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
        if (ui.newProject && readiness.ready) NewProjectDialog(
            name = ui.projectName, folder = ui.projectFolder, canCreate = ui.canCreateProject,
            onNameChange = model::editProjectName, onFolderChange = model::editProjectFolder,
            saving = changingProject,
            error = ui.projectError,
            onDismiss = model::dismissNewProject,
            onCreate = { name, folder -> changeProject { Destination.Chat(onCreateProject(name, folder)) } },
        )
    }
}

