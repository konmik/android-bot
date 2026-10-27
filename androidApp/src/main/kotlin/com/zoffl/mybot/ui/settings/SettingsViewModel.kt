package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import kotlinx.serialization.json.Json
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderLogin
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

enum class SettingsPhase { Loading, Editing, SavingProvider, SavingBackup, BackingUp }
enum class ProviderLoad { Idle, Loading, Failed }

data class SettingsUiState(
    val page: SettingsDestination = SettingsDestination.Home(),
    val providerLoad: ProviderLoad = ProviderLoad.Idle,
    val providerLoadAttempt: Int = 0,
    val phase: SettingsPhase = SettingsPhase.Loading,
    val providerError: String? = null,
    val providerRoute: ProviderRoute? = null,
    val savedBackup: BackupConnection? = null,
    val backup: BackupConnection = BackupConnection(),
    val backupError: String? = null,
    val notice: String? = null,
) {
    val enabled: Boolean get() = phase == SettingsPhase.Editing
    val providerPages: List<ProviderRoute> get() = when (val route = providerRoute) {
        is ProviderRoute.Authentication -> listOfNotNull(route.returnTo as? ProviderRoute.Selection, route)
        is ProviderRoute.Setup -> listOfNotNull(route.returnTo as? ProviderRoute.Selection, route)
        null -> emptyList()
        else -> listOf(route)
    }
}

internal data class SettingsActions(
    val loadProviders: suspend () -> ProviderCatalog,
    val queryProviders: (suspend (ProviderQuery) -> ProviderCatalog)?,
    val refreshProviders: (suspend () -> ProviderCatalog)?,
    val cancelProviderRefresh: () -> Unit,
    val releaseProviders: () -> Unit,
    val loginProvider: ProviderLogin,
    val setDefaultModel: suspend (ModelRef) -> ProviderCatalog,
    val cancelAuth: () -> Unit,
    val onBack: () -> Unit,
    val loadBackup: suspend () -> BackupConnection,
    val saveBackup: suspend (BackupConnection) -> Unit,
    val onBackup: suspend () -> String,
)

internal class SettingsViewModel(private val service: AppStateService, private val savedState: SavedStateHandle = SavedStateHandle()) : ViewModel() {
    val appState = service.state
    private var ui: SettingsUiState
        get() = service.state.value.settings
        set(value) {
            savedState["settings-page"] = Json.encodeToString(SettingsDestination.serializer(), value.page)
            val restoredRoute = when (val route = value.providerRoute) {
                is ProviderRoute.Authentication -> route.returnTo
                else -> route
            }
            savedState["provider-route"] = restoredRoute?.let { Json.encodeToString(ProviderRoute.serializer(), it) }
            service.update { it.copy(settings = value) }
        }
    private data class Binding(val service: AppStateService, val scope: CoroutineScope, val actions: SettingsActions) {
        fun saving(value: Boolean) = service.update { it.copy(settingsSaving = value) }
    }
    private var binding: Binding? = null
    private fun currentBinding() = checkNotNull(binding)
    private var previousPage: SettingsDestination = SettingsDestination.Home()
    private var loginJob: Job? = null
    private var entered = false
    private var observationJob: Job? = null

    fun bind(actions: SettingsActions, scope: CoroutineScope = viewModelScope) {
        binding = Binding(service, scope, actions)
    }

    fun start() {
        if (observationJob != null) return
        observationJob = currentBinding().scope.launch {
            launch { loadBackup() }
            launch {
                appState.map { needsCatalog(it.settings.page) to it.settings.providerLoadAttempt }
                    .distinctUntilChanged().collectLatest { loadProviders(ui.page) }
            }
            launch {
                appState.map { it.settings.page }.distinctUntilChanged().collectLatest { pageChanged(it) }
            }
            launch {
                appState.map { it.settings.page to (it.settingsCatalog != null) }
                    .distinctUntilChanged().collectLatest { refreshPage(it.first) }
            }
        }
    }

    fun enter(page: SettingsDestination) {
        if (entered) return
        entered = true
        val restoredPage = savedState.get<String>("settings-page")?.let { Json.decodeFromString(SettingsDestination.serializer(), it) } ?: page
        val restoredRoute = savedState.get<String>("provider-route")?.let { Json.decodeFromString(ProviderRoute.serializer(), it) }
        ui = SettingsUiState(page = restoredPage, providerRoute = restoredRoute)
        previousPage = restoredPage
    }

    override fun onCleared() {
        if (binding != null) leave()
    }

    fun leave() {
        observationJob?.cancel()
        observationJob = null
        loginJob?.cancel()
        loginJob = null
        val current = currentBinding()
        current.saving(false)
        service.update { it.copy(settingsCatalog = null) }
        current.actions.releaseProviders()
        binding = null
    }

    fun needsCatalog(page: SettingsDestination) = page == SettingsDestination.Providers() || page == SettingsDestination.DefaultModel()

    suspend fun loadBackup() {
        if (ui.savedBackup != null) return
        val current = currentBinding()
        current.saving(true)
        try {
            val saved = current.actions.loadBackup()
            ui = ui.copy(savedBackup = saved, backup = saved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ui = ui.copy(backupError = "Could not load the backup settings.")
        } finally {
            ui = ui.copy(phase = SettingsPhase.Editing)
            current.saving(false)
        }
    }

    suspend fun loadProviders(page: SettingsDestination) {
        val current = currentBinding()
        if (!needsCatalog(page) || current.service.state.value.settingsCatalog != null) return
        ui = ui.copy(providerLoad = ProviderLoad.Loading, providerError = null)
        try {
            current.service.showCatalog(current.actions.loadProviders())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ui = ui.copy(providerError = error.message, providerLoad = ProviderLoad.Failed)
        } finally {
            if (ui.providerLoad == ProviderLoad.Loading) ui = ui.copy(providerLoad = ProviderLoad.Idle)
        }
    }

    suspend fun pageChanged(page: SettingsDestination) {
        val current = currentBinding()
        if (previousPage == SettingsDestination.BackupConnection() && page != previousPage) ui = ui.copy(backupError = null)
        if (previousPage == SettingsDestination.DefaultModel() && page != previousPage) {
            current.actions.cancelProviderRefresh()
            if (current.service.state.value.settingsCatalog != null) current.actions.queryProviders?.let { query ->
                try { current.service.showCatalog(query(ProviderQuery())) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { ui = ui.copy(providerError = error.message) }
            }
        }
        if (page != previousPage && page == SettingsDestination.BackupConnection()) ui.savedBackup?.let { ui = ui.copy(backup = it) }
        previousPage = page
    }

    suspend fun refreshPage(page: SettingsDestination) {
        val current = currentBinding()
        if (page == SettingsDestination.DefaultModel() && current.service.state.value.settingsCatalog != null) {
            current.actions.refreshProviders?.let { refresh ->
                try { current.service.showCatalog(refresh()) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { ui = ui.copy(providerError = error.message) }
            }
        }
    }

    fun navigate(destination: SettingsDestination) {
        if (!ui.enabled) return
        ui = ui.copy(notice = null)
        ui = ui.copy(page = destination)
    }

    private fun query(current: Binding, value: ProviderQuery) {
        current.actions.queryProviders?.let { queryCatalog -> current.scope.launch {
            try { current.service.showCatalog(queryCatalog(value)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { ui = ui.copy(providerError = error.message) }
        } }
    }

    fun queryProviders(value: ProviderQuery) = query(currentBinding(), value)

    private fun navigateProvider(current: Binding, destination: ProviderRoute?) {
        ui = ui.copy(providerRoute = destination)
        if (destination == null) query(current, ProviderQuery())
    }

    fun navigateProvider(destination: ProviderRoute?) = navigateProvider(currentBinding(), destination)

    fun providerBack() {
        val current = currentBinding()
        when (val route = ui.providerRoute) {
            is ProviderRoute.Authentication -> {
                navigateProvider(current, route.returnTo)
                loginJob?.cancel()
                loginJob = null
                current.actions.cancelAuth()
            }
            is ProviderRoute.Selection -> navigateProvider(current, null)
            is ProviderRoute.Setup -> navigateProvider(current, route.returnTo)
            null -> if (ui.enabled) {
                val parent = ui.page.parent
                if (parent == null) current.actions.onBack() else ui = ui.copy(page = parent)
            }
            else -> navigateProvider(current, null)
        }
    }

    fun chooseConfiguredProvider(providerId: String) {
        if (!ui.enabled) return
        val provider = currentBinding().service.state.value.settingsCatalog?.providers
            ?.firstOrNull { it.id == providerId } ?: return
        val method = provider.methods.singleOrNull()
        if (method == null) navigateProvider(ProviderRoute.ProviderMethods(providerId))
        else startLogin(providerId, method.id, null)
    }

    fun startLogin(provider: String, method: String, returnTo: ProviderRoute?) {
        val current = currentBinding()
        val option = current.service.state.value.settingsCatalog?.providers?.first { it.id == provider }
            ?.methods?.first { it.id == method } ?: return
        if (!option.interactive) {
            navigateProvider(current, ProviderRoute.Setup(provider, method, returnTo))
            return
        }
        val request = ProviderRoute.Authentication(provider, method, returnTo)
        ui = ui.copy(providerError = null, providerRoute = request)
        loginJob = current.scope.launch {
            try {
                val authenticated = current.actions.loginProvider(provider, method)
                if (ui.providerRoute === request) {
                    current.service.showCatalog(authenticated)
                    navigateProvider(current, null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (ui.providerRoute === request) {
                    ui = ui.copy(providerError = error.message)
                    navigateProvider(current, null)
                }
            }
        }
    }

    fun reloadProviders() {
        if (!ui.enabled) return
        val current = currentBinding()
        ui = ui.copy(phase = SettingsPhase.SavingProvider, providerError = null)
        current.saving(true)
        current.scope.launch {
            try { current.service.showCatalog(current.actions.loadProviders()) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { ui = ui.copy(providerError = error.message) }
            finally {
                ui = ui.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

    fun saveDefault(ref: ModelRef) {
        val current = currentBinding()
        ui = ui.copy(providerError = null)
        current.scope.launch {
            try { current.service.showCatalog(current.actions.setDefaultModel(ref)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { ui = ui.copy(providerError = error.message) }
        }
    }

    fun retryProviders() { ui = ui.copy(providerLoadAttempt = ui.providerLoadAttempt + 1) }
    fun queryModels(search: String, scope: String?) = query(currentBinding(), ProviderQuery(modelSearch = search, scope = scope))

    fun addProvider() {
        ui = ui.copy(providerRoute = ProviderRoute.AuthMethods())
        navigate(SettingsDestination.Providers())
    }

    fun editBackup(connection: BackupConnection) {
        if (ui.enabled) ui = ui.copy(backup = connection, backupError = null)
    }

    fun retryBackup() {
        if (!ui.enabled) return
        ui = ui.copy(phase = SettingsPhase.Loading, backupError = null)
        currentBinding().scope.launch { loadBackup() }
    }

    fun saveConnection() {
        if (!ui.enabled || ui.savedBackup == null) return
        val current = currentBinding()
        val connection = ui.backup.normalized()
        val error = connection.validationError()
        ui = ui.copy(backupError = error)
        if (error != null) return
        ui = ui.copy(phase = SettingsPhase.SavingBackup)
        current.saving(true)
        current.scope.launch {
            try {
                current.actions.saveBackup(connection)
                ui = ui.copy(savedBackup = connection, backupError = null, notice = "Backup settings saved.")
                ui = ui.copy(page = SettingsDestination.Home())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ui = ui.copy(backupError = "Could not save the backup settings. Try again.")
            } finally {
                ui = ui.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

    fun runBackup() {
        if (!ui.enabled) return
        val current = currentBinding()
        ui = ui.copy(notice = null)
        if (current.service.state.value.actionsRunning) {
            ui = ui.copy(backupError = BackupBusyException().message)
            return
        }
        ui = ui.copy(phase = SettingsPhase.BackingUp, backupError = null)
        current.saving(true)
        current.scope.launch {
            try { ui = ui.copy(notice = "Backup saved as ${current.actions.onBackup()}.") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (busy: BackupBusyException) { ui = ui.copy(backupError = busy.message) }
            catch (_: Exception) { ui = ui.copy(backupError = "Could not complete the backup. Check the saved connection and try again.") }
            finally {
                ui = ui.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

    fun openDeviceControl(open: () -> Unit) { if (ui.enabled) open() }

    fun defaultModelSummary(catalog: ProviderCatalog?): String = catalog?.defaultModel?.let { ref ->
        "${catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider}"
    }.orEmpty()
}
