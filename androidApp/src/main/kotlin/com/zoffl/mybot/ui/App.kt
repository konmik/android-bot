package com.zoffl.mybot.ui

import com.zoffl.mybot.device.AdbSetup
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import com.zoffl.mybot.ui.settings.settingsTransitionMetadata
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.DialogSceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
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
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupViewModel
import com.zoffl.mybot.ui.adb.AdbPairingService
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.theme.systemColorScheme
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.AuthResponse
import com.zoffl.mybot.settings.ProviderLogin
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import kotlin.time.Duration.Companion.seconds

fun interface BackNavigationHandler {
    @Composable
    operator fun invoke(enabled: Boolean, onBack: () -> Unit)
}

private val navigationStateConfiguration = SavedStateConfiguration {
    serializersModule = SerializersModule {
        polymorphic(NavKey::class) {
            subclass(Destination.Main::class, Destination.Main.serializer())
            subclass(Destination.NewProject::class, Destination.NewProject.serializer())
            subclass(Destination.Chat::class, Destination.Chat.serializer())
            subclass(Destination.Settings::class, Destination.Settings.serializer())
            subclass(Destination.AdbSetup::class, Destination.AdbSetup.serializer())
        }
    }
}

@Composable
internal fun App(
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
    awaitMonitorTick: suspend () -> Unit = { kotlinx.coroutines.delay(2.seconds) },
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    saveScreenCredential: suspend (com.zoffl.mybot.settings.ScreenCredentialDraft) -> Unit = { error("Screen credential settings are unavailable.") },
    removeScreenCredential: suspend () -> Unit = { error("Screen credential settings are unavailable.") },
    onLoadOlder: () -> Unit = {},
    onSendImages: SendChatImages? = null,
    navigationRequest: Destination? = null,
    onNavigationRequestHandled: () -> Unit = {},
    chatRequest: ChatNavigationRequest? = null,
    onChatRequestHandled: (String) -> Unit = {},
    appStateService: AppStateService = koinInject(),
    model: AppViewModel = viewModel { AppViewModel(createSavedStateHandle(), appStateService) },
    providerModel: ProviderCatalogViewModel = viewModel { ProviderCatalogViewModel(appStateService) },
    adbSetupModel: AdbSetupViewModel = viewModel {
        AdbSetupViewModel(createSavedStateHandle(), appStateService, AdbSetup.enabled, AdbPairingService.status)
    },
) {
    val ui by model.state.collectAsState()
    val appState by model.appState.collectAsState()
    val state = appState.chat
    val notice = appState.notice
    val modelReadiness = appState.modelReadiness
    val backStack = rememberNavBackStack(navigationStateConfiguration, Destination.Main())
    val savedState = rememberSaveableStateHolder()
    val readiness = appState.readiness
    val currentReadiness by rememberUpdatedState(readiness)
    val chatActions = com.zoffl.mybot.ui.chat.ChatActions(
        send = { if (currentReadiness.ready) onSend(it) },
        sendImages = onSendImages?.let { send -> SendChatImages { prompt, images -> currentReadiness.ready && send(prompt, images) } },
        loadOlder = { if (currentReadiness.ready) onLoadOlder() },
    )
    suspend fun updateCatalog(action: suspend () -> ProviderCatalog) = providerModel.updateCatalog(action)
    fun changeProject(action: suspend () -> Destination.Chat) = model.changeProject(action)
    LaunchedEffect(navigationRequest) {
        navigationRequest?.let { destination ->
            if (backStack.last() != destination) backStack.add(destination)
            onNavigationRequestHandled()
        }
    }
    LaunchedEffect(ui.newProject, readiness.ready) {
        if (ui.newProject && readiness.ready) {
            if (backStack.none { it is Destination.NewProject }) backStack.add(Destination.NewProject())
        } else backStack.removeAll { it is Destination.NewProject }
    }
    LaunchedEffect(ui.openedChat) {
        ui.openedChat?.let { destination ->
            if (backStack.last() != destination) backStack.add(destination)
            model.consumeOpenedChat(destination)
        }
    }
    LaunchedEffect(modelReadiness) { providerModel.loadProviders(loadProviders) }
    LaunchedEffect(chatRequest, readiness.ready) {
        chatRequest?.let { model.openChatRequest(it, onSelectProject) }
    }
    LaunchedEffect(ui.requestedChat) {
        val result = ui.requestedChat ?: return@LaunchedEffect
        backStack.clear()
        backStack.add(Destination.Main())
        if (result.destination is Destination.Chat) backStack.add(result.destination)
        onChatRequestHandled(result.requestId)
        model.consumeRequestedChat(result)
    }
    LaunchedEffect(readiness.ready, backStack.last(), state.phase, notice) {
        model.reconcileDestination(backStack.last() as Destination, onSelectProject,
            onReset = { backStack.clear(); backStack.add(Destination.Main()) })
    }
    val back = {
        if (backStack.last() is Destination.NewProject) model.cancelNewProject()
        else if (!model.consumeBack() && backStack.size > 1) {
            backStack.removeAt(backStack.lastIndex)
        }
        Unit
    }
    backHandler(backStack.size > 1, back)
    MaterialTheme(colorScheme = systemColorScheme()) {
        val settingsTransitions = settingsTransitionMetadata(LocalLayoutDirection.current)
        NavDisplay(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer),
            backStack = backStack, onBack = back,
            sceneStrategies = listOf(DialogSceneStrategy<NavKey>(), SinglePaneSceneStrategy<NavKey>()),
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
            entryProvider = entryProvider {
            entry<Destination.Main> {
                MainScreen(
                    appStateService = appStateService,
                    onOpenChat = { changeProject { onSelectProject(null); Destination.Chat() } },
                    onSelectProject = { id -> changeProject { onSelectProject(id); Destination.Chat(id) } },
                    onNewProject = { model.openNewProject() },
                    onOpenSettings = {
                        model.openSettings()
                        backStack.add(Destination.Settings(SettingsDestination.Home()))
                    },
                    onDeviceControlSettings = { backStack.add(Destination.AdbSetup()) },
                    onModelSettings = {
                        model.openSettings()
                        backStack.add(Destination.Settings(SettingsDestination.Providers()))
                    },
                    onScreenCredentialSettings = {
                        model.openSettings()
                        backStack.add(Destination.Settings(SettingsDestination.ScreenCredential()))
                    },
                )
            }
            entry<Destination.Chat> { destination ->
                if (model.canDisplayChat(destination.projectId, appState)) {
                    savedState.SaveableStateProvider(destination.projectId ?: "chat") {
                        com.zoffl.mybot.ui.chat.ChatRoute(
                            appStateService = appStateService, destination = destination, actions = chatActions,
                            onBack = back,
                            onClear = { changeProject { onClearProject(); destination } })
                    }
                }
            }
            entry<Destination.NewProject>(metadata = DialogSceneStrategy.dialog()) {
                NewProjectDialog(onCreateProject, model::projectCreated, model::cancelNewProject, service = appStateService)
            }
            entry<Destination.AdbSetup> {
                AdbSetupScreen(onDone = back, model = adbSetupModel)
            }
            entry<Destination.Settings>(metadata = settingsTransitions) { destination ->
                SettingsScreen(
                    appStateService = appStateService,
                    destination = destination,
                    onOpenAdbSetup = { backStack.add(Destination.AdbSetup()) },
                    saveScreenCredential = saveScreenCredential,
                    removeScreenCredential = removeScreenCredential,
                    loadProviders = { updateCatalog(loadProviders) },
                    queryProviders = queryProviders?.let { query -> { request -> updateCatalog { query(request) } } },
                    refreshProviders = refreshProviders?.let { refresh -> { updateCatalog(refresh) } },
                    cancelProviderRefresh = cancelProviderRefresh,
                    releaseProviders = releaseProviders,
                    loginProvider = { provider, method -> updateCatalog { loginProvider(provider, method) } },
                    setDefaultModel = { model -> updateCatalog { setDefaultModel(model) } },
                    respondToAuth = respondToAuth,
                    cancelAuth = cancelAuth,
                    onBack = back,
                    onBackup = onBackup,
                    loadBackup = loadBackup,
                    saveBackup = saveBackup,
                    loadMonitor = loadMonitor,
                    awaitMonitorTick = awaitMonitorTick,
                    loadDiskUsage = loadDiskUsage,
                )
            }
        })
    }
}

