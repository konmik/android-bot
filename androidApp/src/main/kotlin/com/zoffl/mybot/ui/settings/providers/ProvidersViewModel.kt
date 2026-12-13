package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ProvidersUiState(
    val catalog: ProviderCatalog?,
    val loading: Boolean,
    val loadError: String?,
    val effort: ModelEffort?,
)

private fun providerCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

private fun ProviderCatalog.defaultEffort(): ModelEffort? = modelEffort?.takeIf {
    it.model == defaultModel && it.supportedLevels.isNotEmpty()
}

private fun providersUiState(source: ProviderState): ProvidersUiState {
    val catalog = providerCatalog(source)
    return ProvidersUiState(
        catalog = catalog,
        loading = source == Readiness.Loading,
        loadError = (source as? Readiness.Partial)?.state?.error,
        effort = catalog?.defaultEffort(),
    )
}

class ProvidersViewModel(private val session: ProviderModelsClient) : ViewModel() {
    val state: StateFlow<ProvidersUiState> = session.state.map(::providersUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, providersUiState(session.state.value))

    init {
        viewModelScope.launch { session.load().handleFailure { } }
    }

    suspend fun selectEffort(model: ModelRef, level: String): Result<Unit, String> {
        val catalog = providerCatalog(session.state.value) ?: return Result.Success(Unit)
        val effort = catalog.defaultEffort() ?: return Result.Success(Unit)
        if (catalog.refreshing || effort.model != model || effort.level == level || level !in effort.supportedLevels) {
            return Result.Success(Unit)
        }
        return session.setModelEffort(model, level)
    }
}
