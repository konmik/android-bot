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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.zoffl.mybot.backup.BackupBusyException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private enum class SettingsPhase { Loading, Editing, SavingProvider, SavingBackup, BackingUp }
private enum class ProviderLoad { Idle, Loading, Failed }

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
    val actionsRunning = appState.actionsRunning
    val deviceControlConnected = appState.deviceControlConnected
    val credentialStatus = appState.credentialStatus
    val appVersion = appState.appVersion
    val onSaving: (Boolean) -> Unit = { saving -> appStateService.update { it.copy(settingsSaving = saving) } }
    var providerLoad by remember { mutableStateOf(ProviderLoad.Idle) }
    var providerLoadAttempt by remember { mutableStateOf(0) }
    var phase by remember { mutableStateOf(SettingsPhase.Loading) }
    var providerError by remember { mutableStateOf<String?>(null) }
    var providerRoute by remember { mutableStateOf<ProviderRoute?>(null) }
    var loginJob by remember { mutableStateOf<Job?>(null) }
    var savedBackup by remember { mutableStateOf<BackupConnection?>(null) }
    var backup by remember { mutableStateOf(BackupConnection()) }
    var backupError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var previousPage by remember { mutableStateOf(page) }
    val enabled = phase == SettingsPhase.Editing
    val needsCatalog = page == SettingsPage.Providers || page == SettingsPage.DefaultModel
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { loginJob?.cancel(); onSaving(false); releaseProviders() } }
    LaunchedEffect(Unit) {
        onSaving(true)
        try {
            savedBackup = loadBackup()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            backupError = "Could not load the backup settings."
        }
        savedBackup?.let { backup = it }
        phase = SettingsPhase.Editing
        onSaving(false)
    }
    LaunchedEffect(needsCatalog, providerLoadAttempt) {
        if (!needsCatalog || catalog != null) return@LaunchedEffect
        providerLoad = ProviderLoad.Loading
        providerError = null
        try {
            appStateService.showCatalog(loadProviders())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            providerError = error.message
            providerLoad = ProviderLoad.Failed
        } finally {
            if (providerLoad == ProviderLoad.Loading) providerLoad = ProviderLoad.Idle
        }
    }
    LaunchedEffect(page) {
        if (previousPage == SettingsPage.BackupConnection && page != previousPage) backupError = null
        if (previousPage == SettingsPage.DefaultModel && page != previousPage) {
            cancelProviderRefresh()
            if (catalog != null) queryProviders?.let { query ->
                try { appStateService.showCatalog(query(com.zoffl.mybot.settings.ProviderQuery())) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { providerError = error.message }
            }
        }
        previousPage = page
        if (page == SettingsPage.BackupConnection) savedBackup?.let { backup = it }
    }
    LaunchedEffect(page, catalog != null) {
        if (page == SettingsPage.DefaultModel && catalog != null) refreshProviders?.let { refresh ->
            try { appStateService.showCatalog(refresh()) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { providerError = error.message }
        }
    }
    fun navigate(destination: SettingsPage) {
        if (phase != SettingsPhase.Editing) return
        notice = null
        onPageChange(destination)
    }
    fun queryProvidersFor(query: com.zoffl.mybot.settings.ProviderQuery) {
        queryProviders?.let { queryCatalog -> scope.launch {
            try { appStateService.showCatalog(queryCatalog(query)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { providerError = error.message }
        } }
    }
    fun navigateProvider(destination: ProviderRoute?) {
        providerRoute = destination
        if (destination == null) queryProvidersFor(com.zoffl.mybot.settings.ProviderQuery())
    }
    fun providerBack() {
        when (val route = providerRoute) {
            is ProviderRoute.Authentication -> {
                navigateProvider(route.returnTo)
                loginJob?.cancel()
                loginJob = null
                cancelAuth()
            }
            is ProviderRoute.Selection -> navigateProvider(null)
            is ProviderRoute.Setup -> navigateProvider(route.returnTo)
            null -> if (phase == SettingsPhase.Editing) onBack()
            else -> navigateProvider(null)
        }
    }
    fun startLogin(provider: String, method: String, returnTo: ProviderRoute?) {
        val option = catalog?.providers?.first { it.id == provider }?.methods?.first { it.id == method } ?: return
        if (!option.interactive) {
            navigateProvider(ProviderRoute.Setup(provider, method, returnTo))
            return
        }
        val request = ProviderRoute.Authentication(provider, method, returnTo)
        providerError = null
        providerRoute = request
        loginJob = scope.launch {
            try {
                val authenticated = loginProvider(provider, method)
                if (providerRoute === request) {
                    appStateService.showCatalog(authenticated)
                    navigateProvider(null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (providerRoute === request) {
                    providerError = error.message
                    navigateProvider(null)
                }
            }
        }
    }
    fun updateProviders(action: suspend () -> ProviderCatalog) {
        if (phase != SettingsPhase.Editing) return
        phase = SettingsPhase.SavingProvider
        providerError = null
        onSaving(true)
        scope.launch {
            try {
                appStateService.showCatalog(action())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                providerError = error.message
            } finally {
                phase = SettingsPhase.Editing
                onSaving(false)
            }
        }
    }
    fun saveDefault(ref: ModelRef) {
        providerError = null
        scope.launch {
            try {
                appStateService.showCatalog(setDefaultModel(ref))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                providerError = error.message
            }
        }
    }
    fun saveConnection() {
        if (phase != SettingsPhase.Editing) return
        if (savedBackup == null) return
        val connection = backup.normalized()
        backupError = connection.validationError()
        if (backupError != null) return
        phase = SettingsPhase.SavingBackup
        onSaving(true)
        scope.launch {
            try {
                saveBackup(connection)
                savedBackup = connection
                backupError = null
                notice = "Backup settings saved."
                onPageChange(SettingsPage.Home)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                backupError = "Could not save the backup settings. Try again."
            } finally {
                phase = SettingsPhase.Editing
                onSaving(false)
            }
        }
    }
    fun runBackup() {
        if (phase != SettingsPhase.Editing) return
        notice = null
        if (actionsRunning) {
            backupError = BackupBusyException().message
            return
        }
        phase = SettingsPhase.BackingUp
        backupError = null
        onSaving(true)
        scope.launch {
            try {
                notice = "Backup saved as ${onBackup()}."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (busy: BackupBusyException) {
                backupError = busy.message
            } catch (_: Exception) {
                backupError = "Could not complete the backup. Check the saved connection and try again."
            } finally {
                phase = SettingsPhase.Editing
                onSaving(false)
            }
        }
    }
    val layoutDirection = LocalLayoutDirection.current
    val providerPages = when (val route = providerRoute) {
        is ProviderRoute.Selection -> listOf(route)
        is ProviderRoute.Authentication -> listOfNotNull(route.returnTo as? ProviderRoute.Selection, route)
        else -> emptyList()
    }
    NavDisplay(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer),
        transitionSpec = { settingsTransition(layoutDirection) },
        popTransitionSpec = { settingsTransition(layoutDirection, pop = true) },
        predictivePopTransitionSpec = { settingsTransition(layoutDirection, pop = true) },
        backStack = listOfNotNull(page.parent, page) + providerPages,
        onBack = ::providerBack,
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
                            IconButton(onClick = ::providerBack, enabled = enabled) {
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
                                loadedCatalog?.defaultModel?.let { ref ->
                                    "${loadedCatalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${loadedCatalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider}"
                                }.orEmpty(),
                                deviceControlConnected,
                                savedBackup?.host, enabled, ::navigate, ::runBackup)
                            SettingsPage.Providers -> if (loadedCatalog != null) ProvidersScreen(loadedCatalog,
                                phase == SettingsPhase.Loading || phase == SettingsPhase.SavingProvider,
                                providerFailure ?: providerError, { updateProviders(loadProviders) },
                                { navigate(SettingsPage.DefaultModel) },
                                providerRoute, ::navigateProvider, ::startLogin, enabled)
                            else {
                                (providerFailure ?: providerError)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                                if (enabled && providerLoad == ProviderLoad.Failed) TextButton(onClick = { providerLoadAttempt++ }) { Text("Retry") }
                            }
                            SettingsPage.DefaultModel -> if (loadedCatalog != null) DefaultModelScreen(
                                loadedCatalog, enabled, providerFailure ?: providerError ?: loadedCatalog.selectionError,
                                ::saveDefault,
                                { search, modelScope -> queryProviders?.let { query ->
                                    scope.launch {
                                        try { appStateService.showCatalog(query(com.zoffl.mybot.settings.ProviderQuery(modelSearch = search, scope = modelScope))) }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (error: Exception) { providerError = error.message }
                                    }
                                } },
                                { providerRoute = ProviderRoute.AuthMethods; navigate(SettingsPage.Providers) },
                                { updateProviders(loadProviders) },
                            ) else {
                                (providerFailure ?: providerError)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                                if (enabled && providerLoad == ProviderLoad.Failed) TextButton(onClick = { providerLoadAttempt++ }) { Text("Retry") }
                            }
                            SettingsPage.DeviceControl -> DeviceControlScreen(deviceControlConnected, enabled) {
                                if (phase == SettingsPhase.Editing) onDeviceControlSettings()
                            }
                            SettingsPage.ScreenCredential -> com.zoffl.mybot.ui.settings.screencredential.ScreenCredentialScreen(
                                credentialStatus, saveScreenCredential, removeScreenCredential)
                            SettingsPage.BackupConnection -> if (savedBackup != null) BackupConnectionScreen(backup, backupError, enabled,
                                { if (phase == SettingsPhase.Editing) { backup = it; backupError = null } }, ::saveConnection, onBack)
                            else {
                                backupError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                                if (phase == SettingsPhase.Editing) TextButton(onClick = {
                                    phase = SettingsPhase.Loading
                                    backupError = null
                                    onSaving(true)
                                    scope.launch {
                                        try {
                                            val loaded = loadBackup()
                                            savedBackup = loaded
                                            backup = loaded
                                            backupError = null
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            backupError = "Could not load the backup settings."
                                        } finally {
                                            phase = SettingsPhase.Editing
                                            onSaving(false)
                                        }
                                    }
                                }) { Text("Retry") }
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
                    ProviderSelectionScreen(loaded, route.method, ::queryProvidersFor,
                        { provider -> startLogin(provider, route.method, route) }, ::providerBack)
                }
            }
            entry<ProviderRoute.Authentication>(clazzContentKey = { "provider-auth:${it.provider}:${it.method}" }) { route ->
                val providerName = catalog?.providers?.firstOrNull { it.id == route.provider }?.name ?: route.provider
                ProviderAuthScreen(providerAuth, providerName, respondToAuth, ::providerBack)
            }
        },
    )
}
