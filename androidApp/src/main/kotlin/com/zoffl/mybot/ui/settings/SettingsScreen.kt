package com.zoffl.mybot.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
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
    page: SettingsPage,
    onPageChange: (SettingsPage) -> Unit,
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
    onDeviceControlSettings: () -> Unit = {},
    saveScreenCredential: suspend (com.zoffl.mybot.settings.ScreenCredentialDraft) -> Unit = { error("Screen credential settings are unavailable.") },
    removeScreenCredential: suspend () -> Unit = { error("Screen credential settings are unavailable.") },
    loadMonitor: suspend () -> MonitorSnapshot = { MonitorSnapshot() },
    loadDiskUsage: suspend () -> DiskSnapshot = { DiskSnapshot() },
    appStateService: AppStateService = koinInject(),
) {
    val appState by appStateService.state.collectAsState()
    val catalog = appState.settingsCatalog
    val providerFailure = appState.providerFailure
    val providerAuth = appState.providerAuth
    val deviceControlConnected = appState.deviceControlConnected
    val credentialStatus = appState.credentialStatus
    val appVersion = appState.appVersion
    val scope = rememberCoroutineScope()
    val model: SettingsViewModel = viewModel()
    model.bind(appStateService, scope, SettingsActions(onPageChange, loadProviders, queryProviders,
        refreshProviders, cancelProviderRefresh, releaseProviders, loginProvider, setDefaultModel,
        cancelAuth, onBack, loadBackup, saveBackup, onBackup))
    val ui = model.state
    val phase = ui.phase
    val providerLoad = ui.providerLoad
    val providerLoadAttempt = ui.providerLoadAttempt
    val providerError = ui.providerError
    val providerRoute = ui.providerRoute
    val savedBackup = ui.savedBackup
    val backup = ui.backup
    val backupError = ui.backupError
    val notice = ui.notice
    val enabled = ui.enabled
    val needsCatalog = model.needsCatalog(page)
    DisposableEffect(model) {
        model.enter(page)
        onDispose { model.leave() }
    }
    LaunchedEffect(model) { model.loadBackup() }
    LaunchedEffect(needsCatalog, providerLoadAttempt) { model.loadProviders(page) }
    LaunchedEffect(page) { model.pageChanged(page) }
    LaunchedEffect(page, catalog != null) { model.refreshPage(page) }
    val layoutDirection = LocalLayoutDirection.current
    val providerPages = ui.providerPages
    NavDisplay(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer),
        transitionSpec = { settingsTransition(layoutDirection) },
        popTransitionSpec = { settingsTransition(layoutDirection, pop = true) },
        predictivePopTransitionSpec = { settingsTransition(layoutDirection, pop = true) },
        backStack = listOfNotNull(page.parent, page) + providerPages,
        entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(), rememberViewModelStoreNavEntryDecorator()),
        onBack = model::providerBack,
        entryProvider = entryProvider {
            entry<SettingsPage> { displayedPage ->
                val scrollState = rememberScrollState()
                val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
                Scaffold(
                    modifier = Modifier.fillMaxSize().imePadding().then(
                        if (displayedPage == SettingsPage.Home) Modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else Modifier),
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
                        if (displayedPage == SettingsPage.Home) {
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
                        } else {
                            TopAppBar(
                                title = { Text(displayedPage.title, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                navigationIcon = navigationIcon,
                                colors = colors,
                            )
                        }
                    },
                ) { insets ->
                    Column(Modifier.fillMaxSize().padding(insets)
                        .then(if (displayedPage == SettingsPage.DefaultModel) Modifier else Modifier.verticalScroll(scrollState))
                        .padding(horizontal = 16.dp).padding(top = 16.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        val loadedCatalog = catalog
                        if (displayedPage == page) notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        when (displayedPage) {
                            SettingsPage.AppInformation -> AppInformationScreen(appVersion, loadMonitor, loadDiskUsage, displayedPage == page)
                            SettingsPage.Home -> SettingsHomeScreen(
                                model.defaultModelSummary(loadedCatalog),
                                deviceControlConnected,
                                savedBackup?.host, enabled, model::navigate, model::runBackup)
                            SettingsPage.Providers -> if (loadedCatalog != null) ProvidersScreen(loadedCatalog,
                                phase == SettingsPhase.Loading || phase == SettingsPhase.SavingProvider,
                                providerFailure ?: providerError, model::reloadProviders,
                                { model.navigate(SettingsPage.DefaultModel) },
                                providerRoute, model::navigateProvider, model::startLogin, model::chooseConfiguredProvider, enabled)
                            else {
                                (providerFailure ?: providerError)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                                if (enabled && providerLoad == ProviderLoad.Failed) TextButton(onClick = model::retryProviders) { Text("Retry") }
                            }
                            SettingsPage.DefaultModel -> if (loadedCatalog != null) DefaultModelScreen(
                                loadedCatalog, enabled, providerFailure ?: providerError ?: loadedCatalog.selectionError,
                                model::saveDefault,
                                model::queryModels,
                                model::addProvider,
                                model::reloadProviders,
                            ) else {
                                (providerFailure ?: providerError)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                                if (enabled && providerLoad == ProviderLoad.Failed) TextButton(onClick = model::retryProviders) { Text("Retry") }
                            }
                            SettingsPage.DeviceControl -> DeviceControlScreen(deviceControlConnected, enabled) {
                                model.openDeviceControl(onDeviceControlSettings)
                            }
                            SettingsPage.ScreenCredential -> com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialScreen(
                                credentialStatus, saveScreenCredential, removeScreenCredential)
                            SettingsPage.BackupConnection -> if (savedBackup != null) BackupConnectionScreen(backup, backupError, enabled,
                                model::editBackup, model::saveConnection, onBack)
                            else {
                                backupError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                                if (phase == SettingsPhase.Editing) TextButton(onClick = model::retryBackup) { Text("Retry") }
                            }
                        }
                        if (displayedPage == SettingsPage.Home) {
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
            entry<ProviderRoute.Selection>(clazzContentKey = { "provider-selection:${it.method}" }) { route ->
                catalog?.let { loaded ->
                    ProviderSelectionScreen(loaded, route.method, model::queryProviders,
                        { provider -> model.startLogin(provider, route.method, route) }, model::providerBack)
                }
            }
            entry<ProviderRoute.Authentication>(clazzContentKey = { "provider-auth:${it.provider}:${it.method}" }) { route ->
                val providerName = catalog?.providers?.firstOrNull { it.id == route.provider }?.name ?: route.provider
                ProviderAuthScreen(providerAuth, providerName, respondToAuth, model::providerBack)
            }
        },
    )
}
