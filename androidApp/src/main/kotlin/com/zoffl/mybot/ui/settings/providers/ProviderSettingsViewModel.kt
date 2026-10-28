package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.ProviderLoad
import com.zoffl.mybot.ui.settings.SettingsDestination
import com.zoffl.mybot.ui.settings.SettingsPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal data class ProviderSettingsActions(
    val loadProviders: suspend () -> ProviderCatalog,
    val queryProviders: (suspend (ProviderQuery) -> ProviderCatalog)?,
    val refreshProviders: (suspend () -> ProviderCatalog)?,
    val cancelProviderRefresh: () -> Unit,
    val releaseProviders: () -> Unit,
    val setDefaultModel: suspend (ModelRef) -> ProviderCatalog,
)

internal class ProviderSettingsViewModel(private val service: AppStateService) : ViewModel() {
    val appState = service.state
    private var ui
        get() = service.state.value.settings
        set(value) { service.update { it.copy(settings = value) } }
    private data class Binding(val service: AppStateService, val scope: CoroutineScope, val actions: ProviderSettingsActions) {
        fun saving(value: Boolean) = service.update { it.copy(settingsSaving = value) }
    }
    private var binding: Binding? = null
    private fun currentBinding() = checkNotNull(binding)
    private var previousPage: SettingsDestination = SettingsDestination.Home()
    private var observationJob: Job? = null

    fun bind(actions: ProviderSettingsActions, scope: CoroutineScope = viewModelScope) {
        binding = Binding(service, scope, actions)
    }

    fun start() {
        if (observationJob != null) return
        observationJob = currentBinding().scope.launch {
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
            launch {
                appState.map { it.settings.providerRoute }.distinctUntilChanged().drop(1).collectLatest {
                    if (it == null && service.state.value.settingsCatalog != null) currentBinding().actions.queryProviders?.let { query ->
                        try { service.showCatalog(query(ProviderQuery())) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) { ui = ui.copy(providerError = error.message) }
                    }
                }
            }
        }
    }

    override fun onCleared() { if (binding != null) leave() }

    fun leave() {
        observationJob?.cancel()
        observationJob = null
        val current = currentBinding()
        service.update { it.copy(settingsCatalog = null) }
        current.actions.releaseProviders()
        binding = null
    }

    fun needsCatalog(page: SettingsDestination) = page == SettingsDestination.Providers() || page == SettingsDestination.DefaultModel()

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
        if (previousPage == SettingsDestination.DefaultModel() && page != previousPage) {
            current.actions.cancelProviderRefresh()
            if (current.service.state.value.settingsCatalog != null) current.actions.queryProviders?.let { query ->
                try { current.service.showCatalog(query(ProviderQuery())) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { ui = ui.copy(providerError = error.message) }
            }
        }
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

    private fun query(current: Binding, value: ProviderQuery) {
        current.actions.queryProviders?.let { queryCatalog -> current.scope.launch {
            try { current.service.showCatalog(queryCatalog(value)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { ui = ui.copy(providerError = error.message) }
        } }
    }

    fun queryProviders(value: ProviderQuery) = query(currentBinding(), value)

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

}
