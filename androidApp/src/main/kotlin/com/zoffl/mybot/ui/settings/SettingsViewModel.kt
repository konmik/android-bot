package com.zoffl.mybot.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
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

internal enum class SettingsPhase { Loading, Editing, SavingProvider, SavingBackup, BackingUp }
internal enum class ProviderLoad { Idle, Loading, Failed }

internal data class SettingsUiState(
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
        is ProviderRoute.Selection -> listOf(route)
        is ProviderRoute.Authentication -> listOfNotNull(route.returnTo as? ProviderRoute.Selection, route)
        else -> emptyList()
    }
}

internal data class SettingsActions(
    val onPageChange: (SettingsPage) -> Unit,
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

internal class SettingsViewModel : ViewModel() {
    var state by mutableStateOf(SettingsUiState())
        private set
    private data class Binding(val service: AppStateService, val scope: CoroutineScope, val actions: SettingsActions) {
        fun saving(value: Boolean) = service.update { it.copy(settingsSaving = value) }
    }
    private var binding: Binding? = null
    private fun currentBinding() = checkNotNull(binding)
    private var previousPage = SettingsPage.Home
    private var loginJob: Job? = null

    fun bind(service: AppStateService, scope: CoroutineScope, actions: SettingsActions) {
        binding = Binding(service, scope, actions)
    }

    fun enter(page: SettingsPage) {
        state = SettingsUiState()
        previousPage = page
    }

    fun leave() {
        loginJob?.cancel()
        loginJob = null
        val current = currentBinding()
        current.saving(false)
        current.actions.releaseProviders()
        binding = null
        state = SettingsUiState()
    }

    fun needsCatalog(page: SettingsPage) = page == SettingsPage.Providers || page == SettingsPage.DefaultModel

    suspend fun loadBackup() {
        val current = currentBinding()
        current.saving(true)
        try {
            val saved = current.actions.loadBackup()
            state = state.copy(savedBackup = saved, backup = saved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state = state.copy(backupError = "Could not load the backup settings.")
        } finally {
            state = state.copy(phase = SettingsPhase.Editing)
            current.saving(false)
        }
    }

    suspend fun loadProviders(page: SettingsPage) {
        val current = currentBinding()
        if (!needsCatalog(page) || current.service.state.value.settingsCatalog != null) return
        state = state.copy(providerLoad = ProviderLoad.Loading, providerError = null)
        try {
            current.service.showCatalog(current.actions.loadProviders())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            state = state.copy(providerError = error.message, providerLoad = ProviderLoad.Failed)
        } finally {
            if (state.providerLoad == ProviderLoad.Loading) state = state.copy(providerLoad = ProviderLoad.Idle)
        }
    }

    suspend fun pageChanged(page: SettingsPage) {
        val current = currentBinding()
        if (previousPage == SettingsPage.BackupConnection && page != previousPage) state = state.copy(backupError = null)
        if (previousPage == SettingsPage.DefaultModel && page != previousPage) {
            current.actions.cancelProviderRefresh()
            if (current.service.state.value.settingsCatalog != null) current.actions.queryProviders?.let { query ->
                try { current.service.showCatalog(query(ProviderQuery())) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { state = state.copy(providerError = error.message) }
            }
        }
        previousPage = page
        if (page == SettingsPage.BackupConnection) state.savedBackup?.let { state = state.copy(backup = it) }
    }

    suspend fun refreshPage(page: SettingsPage) {
        val current = currentBinding()
        if (page == SettingsPage.DefaultModel && current.service.state.value.settingsCatalog != null) {
            current.actions.refreshProviders?.let { refresh ->
                try { current.service.showCatalog(refresh()) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { state = state.copy(providerError = error.message) }
            }
        }
    }

    fun navigate(destination: SettingsPage) {
        if (!state.enabled) return
        state = state.copy(notice = null)
        currentBinding().actions.onPageChange(destination)
    }

    private fun query(current: Binding, value: ProviderQuery) {
        current.actions.queryProviders?.let { queryCatalog -> current.scope.launch {
            try { current.service.showCatalog(queryCatalog(value)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { state = state.copy(providerError = error.message) }
        } }
    }

    fun queryProviders(value: ProviderQuery) = query(currentBinding(), value)

    private fun navigateProvider(current: Binding, destination: ProviderRoute?) {
        state = state.copy(providerRoute = destination)
        if (destination == null) query(current, ProviderQuery())
    }

    fun navigateProvider(destination: ProviderRoute?) = navigateProvider(currentBinding(), destination)

    fun providerBack() {
        val current = currentBinding()
        when (val route = state.providerRoute) {
            is ProviderRoute.Authentication -> {
                navigateProvider(current, route.returnTo)
                loginJob?.cancel()
                loginJob = null
                current.actions.cancelAuth()
            }
            is ProviderRoute.Selection -> navigateProvider(current, null)
            is ProviderRoute.Setup -> navigateProvider(current, route.returnTo)
            null -> if (state.enabled) current.actions.onBack()
            else -> navigateProvider(current, null)
        }
    }

    fun chooseConfiguredProvider(providerId: String) {
        if (!state.enabled) return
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
        state = state.copy(providerError = null, providerRoute = request)
        loginJob = current.scope.launch {
            try {
                val authenticated = current.actions.loginProvider(provider, method)
                if (state.providerRoute === request) {
                    current.service.showCatalog(authenticated)
                    navigateProvider(current, null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (state.providerRoute === request) {
                    state = state.copy(providerError = error.message)
                    navigateProvider(current, null)
                }
            }
        }
    }

    fun reloadProviders() {
        if (!state.enabled) return
        val current = currentBinding()
        state = state.copy(phase = SettingsPhase.SavingProvider, providerError = null)
        current.saving(true)
        current.scope.launch {
            try { current.service.showCatalog(current.actions.loadProviders()) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { state = state.copy(providerError = error.message) }
            finally {
                state = state.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

    fun saveDefault(ref: ModelRef) {
        val current = currentBinding()
        state = state.copy(providerError = null)
        current.scope.launch {
            try { current.service.showCatalog(current.actions.setDefaultModel(ref)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { state = state.copy(providerError = error.message) }
        }
    }

    fun retryProviders() { state = state.copy(providerLoadAttempt = state.providerLoadAttempt + 1) }
    fun queryModels(search: String, scope: String?) = query(currentBinding(), ProviderQuery(modelSearch = search, scope = scope))

    fun addProvider() {
        state = state.copy(providerRoute = ProviderRoute.AuthMethods)
        navigate(SettingsPage.Providers)
    }

    fun editBackup(connection: BackupConnection) {
        if (state.enabled) state = state.copy(backup = connection, backupError = null)
    }

    fun retryBackup() {
        if (!state.enabled) return
        state = state.copy(phase = SettingsPhase.Loading, backupError = null)
        currentBinding().scope.launch { loadBackup() }
    }

    fun saveConnection() {
        if (!state.enabled || state.savedBackup == null) return
        val current = currentBinding()
        val connection = state.backup.normalized()
        val error = connection.validationError()
        state = state.copy(backupError = error)
        if (error != null) return
        state = state.copy(phase = SettingsPhase.SavingBackup)
        current.saving(true)
        current.scope.launch {
            try {
                current.actions.saveBackup(connection)
                state = state.copy(savedBackup = connection, backupError = null, notice = "Backup settings saved.")
                current.actions.onPageChange(SettingsPage.Home)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                state = state.copy(backupError = "Could not save the backup settings. Try again.")
            } finally {
                state = state.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

    fun runBackup() {
        if (!state.enabled) return
        val current = currentBinding()
        state = state.copy(notice = null)
        if (current.service.state.value.actionsRunning) {
            state = state.copy(backupError = BackupBusyException().message)
            return
        }
        state = state.copy(phase = SettingsPhase.BackingUp, backupError = null)
        current.saving(true)
        current.scope.launch {
            try { state = state.copy(notice = "Backup saved as ${current.actions.onBackup()}.") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (busy: BackupBusyException) { state = state.copy(backupError = busy.message) }
            catch (_: Exception) { state = state.copy(backupError = "Could not complete the backup. Check the saved connection and try again.") }
            finally {
                state = state.copy(phase = SettingsPhase.Editing)
                current.saving(false)
            }
        }
    }

    fun openDeviceControl(open: () -> Unit) { if (state.enabled) open() }

    fun defaultModelSummary(catalog: ProviderCatalog?): String = catalog?.defaultModel?.let { ref ->
        "${catalog.displayModels.firstOrNull { it.ref == ref }?.name ?: ref.modelId} / ${catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider}"
    }.orEmpty()
}
