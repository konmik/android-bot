package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import com.zoffl.mybot.ui.AppStateService
import org.koin.compose.koinInject
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.scene.DialogSceneStrategy
import androidx.navigation3.scene.SinglePaneSceneStrategy
import com.zoffl.mybot.ui.settings.providers.ProviderDialogs
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ProviderLogin
import com.zoffl.mybot.settings.AuthResponse
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.monitor.MonitorSnapshot
import com.zoffl.mybot.monitor.DiskSnapshot
import com.zoffl.mybot.ui.settings.providers.ProvidersScreen
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import com.zoffl.mybot.ui.settings.providerselection.ProviderSelectionScreen
import com.zoffl.mybot.ui.settings.providerauth.ProviderAuthScreen
import com.zoffl.mybot.ui.settings.backupconnection.BackupConnectionScreen
import com.zoffl.mybot.ui.settings.devicecontrol.DeviceControlScreen
import com.zoffl.mybot.ui.settings.defaultmodel.DefaultModelScreen
import com.zoffl.mybot.ui.settings.home.SettingsHomeScreen
import com.zoffl.mybot.ui.settings.appinformation.AppInformationScreen

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    destination: com.zoffl.mybot.ui.Destination.Settings,
    loadProviders: suspend () -> ProviderCatalog,
    queryProviders: (suspend (com.zoffl.mybot.settings.ProviderQuery) -> ProviderCatalog)? = null,
    refreshProviders: (suspend () -> ProviderCatalog)? = null,
    cancelProviderRefresh: () -> Unit = {},
    releaseProviders: () -> Unit = {},
    loginProvider: ProviderLogin,
    setDefaultModel: suspend (ModelRef) -> ProviderCatalog,
    respondToAuth: AuthResponse,
    cancelAuth: () -> Unit,
    onBack: () -> Unit,
    loadBackup: suspend () -> BackupConnection = { error("Backup settings are unavailable.") },
    saveBackup: suspend (BackupConnection) -> Unit = { error("Backup settings are unavailable.") },
    onBackup: suspend () -> String = { error("Backup is unavailable.") },
    onOpenAdbSetup: () -> Unit,
    saveScreenCredential: suspend (com.zoffl.mybot.settings.ScreenCredentialDraft) -> Unit = { error("Screen credential settings are unavailable.") },
    removeScreenCredential: suspend () -> Unit = { error("Screen credential settings are unavailable.") },
    loadMonitor: suspend () -> MonitorSnapshot = { MonitorSnapshot() },
    awaitMonitorTick: suspend () -> Unit,
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    appStateService: AppStateService = koinInject(),
    model: SettingsViewModel = viewModel { SettingsViewModel(appStateService, createSavedStateHandle()).apply { enter(destination.page) } },
    providers: com.zoffl.mybot.ui.settings.providers.ProviderSettingsViewModel = viewModel { com.zoffl.mybot.ui.settings.providers.ProviderSettingsViewModel(appStateService) },
    backup: com.zoffl.mybot.ui.settings.backupconnection.BackupSettingsViewModel = viewModel { com.zoffl.mybot.ui.settings.backupconnection.BackupSettingsViewModel(appStateService) },
    authentication: com.zoffl.mybot.ui.settings.providerauth.ProviderAuthenticationViewModel = viewModel { com.zoffl.mybot.ui.settings.providerauth.ProviderAuthenticationViewModel(appStateService) },
) {
    val appState by model.appState.collectAsState()
    val catalog = appState.settingsCatalog
    val providerFailure = appState.providerFailure
    SideEffect {
        model.bind(onBack)
        providers.bind(com.zoffl.mybot.ui.settings.providers.ProviderSettingsActions(loadProviders, queryProviders,
            refreshProviders, cancelProviderRefresh, releaseProviders, setDefaultModel))
        backup.bind(com.zoffl.mybot.ui.settings.backupconnection.BackupSettingsActions(loadBackup, saveBackup, onBackup))
        providers.start()
        backup.start()
        authentication.start(loginProvider, cancelAuth)
    }
    val ui = appState.settings
    val page = ui.page
    val phase = ui.phase
    val providerLoad = ui.providerLoad
    val providerError = ui.providerError
    val savedBackup = ui.savedBackup
    val backupError = ui.backupError
    val notice = ui.notice
    val enabled = ui.enabled
    val needsCatalog = providers.needsCatalog(page)
    val layoutDirection = LocalLayoutDirection.current
    val providerPages = ui.providerPages
    val pageContent: @Composable (SettingsDestination, @Composable () -> Unit) -> Unit = { displayedPage, content ->
                val scrollState = rememberScrollState()
                val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
                val screenCredential = displayedPage == SettingsDestination.ScreenCredential()
                if (screenCredential) {
                    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
                    LaunchedEffect(imeVisible, scrollBehavior.state.heightOffsetLimit) {
                        if (imeVisible) scrollBehavior.state.heightOffset = scrollBehavior.state.heightOffsetLimit
                    }
                }
                Scaffold(
                    modifier = Modifier.fillMaxSize().imePadding().then(
                        if (displayedPage == SettingsDestination.Home() || screenCredential) Modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else Modifier),
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    topBar = {
                        val navigationIcon: @Composable () -> Unit = {
                            IconButton(onClick = model::providerBack, enabled = enabled) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                        }
                        val colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer)
                        if (displayedPage == SettingsDestination.Home()) {
                            MaterialTheme(typography = MaterialTheme.typography.copy(
                                headlineMedium = MaterialTheme.typography.headlineMedium.copy(fontSize = 36.sp))) {
                                LargeTopAppBar(
                                    title = { Text(displayedPage.title) },
                                    navigationIcon = navigationIcon,
                                    expandedHeight = 179.dp,
                                    colors = colors,
                                    scrollBehavior = scrollBehavior,
                                )
                            }
                        } else if (screenCredential) {
                            MaterialTheme(typography = MaterialTheme.typography.copy(
                                headlineMedium = MaterialTheme.typography.headlineMedium.copy(fontSize = 34.sp))) {
                                LargeTopAppBar(
                                    title = { Text(displayedPage.title, modifier = Modifier.padding(start = 8.dp)) },
                                    navigationIcon = navigationIcon,
                                    expandedHeight = 152.dp,
                                    colors = colors,
                                    scrollBehavior = scrollBehavior,
                                )
                            }
                        } else {
                            TopAppBar(
                                title = { Text(displayedPage.title, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                navigationIcon = navigationIcon,
                                colors = colors,
                            )
                        }
                    },
                ) { insets ->
                    if (screenCredential) {
                        Box(Modifier.fillMaxSize().padding(insets)) { content() }
                    } else {
                        Column(Modifier.fillMaxSize().padding(insets)
                            .then(if (displayedPage == SettingsDestination.DefaultModel() || displayedPage == SettingsDestination.Search() || displayedPage == SettingsDestination.SearchCatalogue()) Modifier else Modifier.verticalScroll(scrollState))
                            .padding(horizontal = 16.dp).padding(top = 16.dp, bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(24.dp)) {
                            if (displayedPage == page) notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            content()
                            if (displayedPage == SettingsDestination.Home()) {
                                backupError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                            }
                            if (displayedPage == page && needsCatalog && providerLoad == ProviderLoad.Loading) {
                                Text("Loading settings...", style = MaterialTheme.typography.bodyMedium)
                            }
                            when (phase) {
                                SettingsPhase.Loading -> Text("Loading settings...", style = MaterialTheme.typography.bodyMedium)
                                SettingsPhase.SavingProvider -> Unit
                                SettingsPhase.SavingBackup -> Text("Saving backup settings...", style = MaterialTheme.typography.bodyMedium)
                                SettingsPhase.BackingUp -> Text("Backing up...", style = MaterialTheme.typography.bodyMedium)
                                SettingsPhase.Editing -> Unit
                            }
                        }
                    }
                }
    }
    NavDisplay(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer),
        transitionSpec = { settingsTransition(layoutDirection) },
        popTransitionSpec = { settingsTransition(layoutDirection, pop = true) },
        predictivePopTransitionSpec = { settingsTransition(layoutDirection, pop = true) },
        backStack = listOfNotNull(page.parent, page) + providerPages,
        sceneStrategies = listOf(DialogSceneStrategy<NavKey>(), SinglePaneSceneStrategy<NavKey>()),
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
        onBack = model::providerBack,
        entryProvider = entryProvider {
            entry<SettingsDestination.Home> {
                pageContent(it) {
                    SettingsHomeScreen(model::navigate, backup::runBackup, service = appStateService)
                }
            }
            entry<SettingsDestination.Providers> {
                pageContent(it) {
                    val loadedCatalog = catalog
                    if (loadedCatalog != null) ProvidersScreen(providers::reloadProviders,
                        { model.navigate(SettingsDestination.DefaultModel()) },
                        model::navigateProvider, model::startLogin, model::chooseConfiguredProvider, service = appStateService)
                    else {
                        (providerFailure ?: providerError)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                        if (enabled && providerLoad == ProviderLoad.Failed) TextButton(onClick = providers::retryProviders) { Text("Retry") }
                    }
                }
            }
            entry<SettingsDestination.DefaultModel> {
                pageContent(it) {
                    val loadedCatalog = catalog
                    if (loadedCatalog != null) DefaultModelScreen(
                        providers::saveDefault,
                        providers::queryModels,
                        model::addProvider,
                        providers::reloadProviders,
                        service = appStateService,
                    ) else {
                        (providerFailure ?: providerError)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                        if (enabled && providerLoad == ProviderLoad.Failed) TextButton(onClick = providers::retryProviders) { Text("Retry") }
                    }
                }
            }
            entry<SettingsDestination.DeviceControl> {
                pageContent(it) {
                    DeviceControlScreen({ model.openDeviceControl(onOpenAdbSetup) }, service = appStateService)
                }
            }
            entry<SettingsDestination.Search> {
                pageContent(it) {
                    com.zoffl.mybot.ui.settings.search.SearchScreen(
                        { model.navigate(SettingsDestination.SearchCatalogue()) },
                        { id -> model.navigate(SettingsDestination.SearchEditor(id, adding = false)) })
                }
            }
            entry<SettingsDestination.SearchCatalogue> {
                pageContent(it) {
                    com.zoffl.mybot.ui.settings.searchcatalogue.SearchCatalogueScreen(
                        { id -> model.navigate(SettingsDestination.SearchEditor(id, adding = true)) })
                }
            }
            entry<SettingsDestination.SearchEditor>(clazzContentKey = { "search-engine:${it.engineId}:${it.adding}" }) { route ->
                com.zoffl.mybot.ui.settings.searchengine.SearchEngineScreen(route,
                    { model.navigate(route.parent) }, { model.navigate(SettingsDestination.Search()) }, model::setSearchEditorBack)
            }
            entry<SettingsDestination.ScreenCredential> {
                pageContent(it) {
                    com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialScreen(
                        saveScreenCredential, removeScreenCredential, service = appStateService)
                }
            }
            entry<SettingsDestination.BackupConnection> {
                pageContent(it) {
                    if (savedBackup != null) BackupConnectionScreen(backup::editBackup, backup::saveConnection, model::providerBack, service = appStateService)
                    else {
                        backupError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                        if (phase == SettingsPhase.Editing) TextButton(onClick = backup::retryBackup) { Text("Retry") }
                    }
                }
            }
            entry<SettingsDestination.AppInformation> {
                pageContent(it) {
                    AppInformationScreen(loadMonitor, loadDiskUsage, awaitMonitorTick, service = appStateService)
                }
            }
            entry<ProviderRoute.AuthMethods>(metadata = DialogSceneStrategy.dialog()) {
                ProviderDialogs(model::navigateProvider, model::startLogin, service = appStateService)
            }
            entry<ProviderRoute.ProviderMethods>(metadata = DialogSceneStrategy.dialog()) {
                ProviderDialogs(model::navigateProvider, model::startLogin, service = appStateService)
            }
            entry<ProviderRoute.Setup>(metadata = DialogSceneStrategy.dialog()) {
                ProviderDialogs(model::navigateProvider, model::startLogin, service = appStateService)
            }
            entry<ProviderRoute.Selection>(clazzContentKey = { "provider-selection:${it.method}" }) { route ->
                catalog?.let {
                    ProviderSelectionScreen(route, providers::queryProviders,
                        { provider -> model.startLogin(provider, route.method, route) }, model::providerBack, service = appStateService)
                }
            }
            entry<ProviderRoute.Authentication>(clazzContentKey = { "provider-auth:${it.provider}:${it.method}" }) { route ->
                ProviderAuthScreen(route, respondToAuth, model::providerBack, service = appStateService)
            }
        },
    )
}
