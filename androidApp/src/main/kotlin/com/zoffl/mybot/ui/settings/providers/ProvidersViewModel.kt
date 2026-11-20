package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ProvidersUiState(
    val catalog: ProviderCatalog?,
    val loading: Boolean,
    val loadError: String?,
    val effort: ModelEffort?,
    val effortSaving: Boolean,
    val effortError: String?,
)

private sealed interface EffortChange {
    data object Idle : EffortChange
    data object Saving : EffortChange
    data class Failed(val model: ModelRef, val message: String) : EffortChange
}

private fun providerCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

private fun ProviderCatalog.defaultEffort(): ModelEffort? = modelEffort?.takeIf {
    it.model == defaultModel && it.supportedLevels.isNotEmpty()
}

private fun providersUiState(source: ProviderState, change: EffortChange): ProvidersUiState {
    val catalog = providerCatalog(source)
    val effort = catalog?.defaultEffort()
    return ProvidersUiState(
        catalog = catalog,
        loading = source == Readiness.Loading,
        loadError = (source as? Readiness.Partial)?.state?.error,
        effort = effort,
        effortSaving = change == EffortChange.Saving,
        effortError = (change as? EffortChange.Failed)?.takeIf { it.model == effort?.model }?.message,
    )
}

class ProvidersViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val effortChange = MutableStateFlow<EffortChange>(EffortChange.Idle)
    val state: StateFlow<ProvidersUiState> = combine(session.state, effortChange, ::providersUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, providersUiState(session.state.value, effortChange.value))

    init {
        viewModelScope.launch { session.load().handleFailure { } }
    }

    fun selectEffort(model: ModelRef, level: String) {
        if (effortChange.value == EffortChange.Saving || !canSelectEffort(model, level)) return
        effortChange.value = EffortChange.Saving
        viewModelScope.launch {
            try {
                if (!canSelectEffort(model, level)) return@launch
                val result = session.setModelEffort(model, level)
                currentCoroutineContext().ensureActive()
                result.handleFailure { effortChange.value = EffortChange.Failed(model, it) }
            } finally {
                if (effortChange.value == EffortChange.Saving) effortChange.value = EffortChange.Idle
            }
        }
    }

    private fun canSelectEffort(model: ModelRef, level: String): Boolean {
        val catalog = providerCatalog(session.state.value) ?: return false
        val effort = catalog.defaultEffort() ?: return false
        return !catalog.refreshing && effort.model == model && effort.level != level && level in effort.supportedLevels
    }
}
