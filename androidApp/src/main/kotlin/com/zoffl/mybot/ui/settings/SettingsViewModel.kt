package com.zoffl.mybot.ui.settings

import androidx.lifecycle.SavedStateHandle
import kotlinx.serialization.json.Json
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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

internal class SettingsViewModel(private val service: AppStateService, private val savedState: SavedStateHandle = SavedStateHandle()) : ViewModel() {
    val appState = service.state
    private var onBack: () -> Unit = {}
    private var searchEditorBack: (() -> Unit)? = null
    private var entered = false
    private var navigationScope: CoroutineScope? = null
    private var navigationObservation: Job? = null
    private var ui: SettingsUiState
        get() = service.state.value.settings
        set(value) {
            savedState["settings-page"] = Json.encodeToString(SettingsDestination.serializer(), value.page)
            val route = (value.providerRoute as? ProviderRoute.Authentication)?.returnTo ?: value.providerRoute.takeUnless { it is ProviderRoute.Authentication }
            savedState["provider-route"] = route?.let { Json.encodeToString(ProviderRoute.serializer(), it) }
            service.update { it.copy(settings = value) }
        }

    fun bind(onBack: () -> Unit, scope: CoroutineScope = viewModelScope) {
        this.onBack = onBack
        navigationScope = scope
        observeNavigation()
    }

    private fun observeNavigation() {
        if (!entered || navigationObservation != null) return
        navigationObservation = navigationScope?.launch {
            service.state.map { it.settings.page to it.settings.providerRoute }.distinctUntilChanged().collect { (page, destination) ->
                savedState["settings-page"] = Json.encodeToString(SettingsDestination.serializer(), page)
                val route = (destination as? ProviderRoute.Authentication)?.returnTo ?: destination.takeUnless { it is ProviderRoute.Authentication }
                savedState["provider-route"] = route?.let { Json.encodeToString(ProviderRoute.serializer(), it) }
            }
        }
    }

    fun enter(page: SettingsDestination) {
        if (entered) return
        entered = true
        val restoredPage = savedState.get<String>("settings-page")?.let { Json.decodeFromString(SettingsDestination.serializer(), it) } ?: page
        val restoredRoute = savedState.get<String>("provider-route")?.let { Json.decodeFromString(ProviderRoute.serializer(), it) }
        ui = SettingsUiState(page = restoredPage, providerRoute = restoredRoute)
        observeNavigation()
    }

    fun navigate(destination: SettingsDestination) {
        if (ui.enabled) ui = ui.copy(page = destination, notice = null)
    }

    fun navigateProvider(destination: ProviderRoute?) { ui = ui.copy(providerRoute = destination) }

    fun setSearchEditorBack(onBack: (() -> Unit)?) { searchEditorBack = onBack }

    fun providerBack() {
        if (ui.page is SettingsDestination.SearchEditor) searchEditorBack?.let { it(); return }
        when (val route = ui.providerRoute) {
            is ProviderRoute.Authentication -> navigateProvider(route.returnTo)
            is ProviderRoute.Selection -> navigateProvider(null)
            is ProviderRoute.Setup -> navigateProvider(route.returnTo)
            null -> if (ui.enabled) {
                val parent = ui.page.parent
                if (parent == null) onBack() else ui = ui.copy(page = parent)
            }
            else -> navigateProvider(null)
        }
    }

    fun chooseConfiguredProvider(providerId: String) {
        if (!ui.enabled) return
        val provider = service.state.value.settingsCatalog?.providers?.firstOrNull { it.id == providerId } ?: return
        val method = provider.methods.singleOrNull()
        if (method == null) navigateProvider(ProviderRoute.ProviderMethods(providerId))
        else startLogin(providerId, method.id, null)
    }

    fun startLogin(provider: String, method: String, returnTo: ProviderRoute?) {
        val option = service.state.value.settingsCatalog?.providers?.first { it.id == provider }?.methods?.first { it.id == method } ?: return
        ui = ui.copy(providerError = null, providerRoute = if (option.interactive)
            ProviderRoute.Authentication(provider, method, returnTo) else ProviderRoute.Setup(provider, method, returnTo))
    }

    fun addProvider() {
        ui = ui.copy(providerRoute = ProviderRoute.AuthMethods())
        navigate(SettingsDestination.Providers())
    }

    fun openDeviceControl(open: () -> Unit) { if (ui.enabled) open() }
}
