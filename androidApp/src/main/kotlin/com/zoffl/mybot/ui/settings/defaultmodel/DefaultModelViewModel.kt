package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DefaultModelUiState(
    val catalog: ProviderCatalog? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

private fun providerCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

private fun canonicalCatalog(source: ProviderState): ProviderCatalog? =
    providerCatalog(source)?.copy(refreshing = false, refreshError = null, modelEffort = null)

private fun ProviderCatalog.withCanonical(canonical: ProviderCatalog?): ProviderCatalog = if (canonical == null) this else copy(
    providers = canonical.providers,
    displayModels = canonical.displayModels,
    defaultModel = canonical.defaultModel,
    refreshing = canonical.refreshing,
    refreshError = canonical.refreshError,
    selectionError = canonical.selectionError,
)

private fun defaultModelState(local: DefaultModelUiState, provider: ProviderState) = DefaultModelUiState(
    catalog = local.catalog?.withCanonical(providerCatalog(provider)),
    loading = local.loading,
    error = local.error,
)

class DefaultModelViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val local = MutableStateFlow(DefaultModelUiState())
    val state: StateFlow<DefaultModelUiState> = combine(local, session.state, ::defaultModelState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, defaultModelState(local.value, session.state.value))

    init {
        viewModelScope.launch {
            session.refresh().handleFailure { error -> local.update { it.copy(error = error) } }
        }
    }

    suspend fun observeModels(search: String = "", scope: String? = null) = coroutineScope {
        var generation = 0L
        var active: Job? = null
        session.state.map(::canonicalCatalog).distinctUntilChanged().collect { snapshot ->
            val current = ++generation
            active?.cancel()
            local.update { it.copy(loading = true, error = null) }
            active = launch {
                val result = captureResult({ it.message ?: "Could not load model settings." }) {
                    session.query(ProviderQuery(modelSearch = search, scope = scope))
                }.flatMap { it }
                currentCoroutineContext().ensureActive()
                if (current != generation || canonicalCatalog(session.state.value) != snapshot) return@launch
                local.update { state ->
                    when (result) {
                        is Result.Success -> state.copy(catalog = result.value, loading = false, error = null)
                        is Result.Failure -> state.copy(loading = false, error = result.error)
                    }
                }
            }
        }
    }

    suspend fun select(model: ModelRef): Result<Unit, String> = session.setDefault(model)
}
