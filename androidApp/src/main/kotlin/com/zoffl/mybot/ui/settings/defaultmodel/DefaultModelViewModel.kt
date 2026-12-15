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
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface DefaultModelUiState {
    data object Loading : DefaultModelUiState
    data class Loaded(val catalog: ProviderCatalog, val error: String? = null) : DefaultModelUiState
    data class Failed(val error: String) : DefaultModelUiState
}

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

class DefaultModelViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val stateful: Stateful<DefaultModelUiState> = stateful(
        scope = viewModelScope,
        initial = DefaultModelUiState.Loading,
        reduce = { provider ->
            val canonical = providerCatalog(provider)
            if (canonical != null && this is DefaultModelUiState.Loaded) copy(catalog = catalog.withCanonical(canonical))
            else this
        },
        combined = session.state,
    )
    val state: StateFlow<DefaultModelUiState> = stateful.state
    private val generation = AtomicLong(0L)
    @Volatile private var activeSearch: String = ""
    @Volatile private var activeScope: String? = null

    init {
        viewModelScope.launch {
            session.refresh().handleFailure { error ->
                stateful.update {
                    when (this) {
                        is DefaultModelUiState.Loaded -> copy(error = error)
                        DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> DefaultModelUiState.Failed(error)
                    }
                }
            }
        }
        viewModelScope.launch {
            var activeQuery: Job? = null
            session.state.map(::canonicalCatalog).distinctUntilChanged().collect {
                activeQuery?.cancel()
                activeQuery = launch { query(activeSearch, activeScope) }
            }
        }
    }

    suspend fun query(search: String = "", scope: String? = null) {
        activeSearch = search
        activeScope = scope
        val stamp = generation.incrementAndGet()
        val result = captureResult({ it.message ?: "Could not load model settings." }) {
            session.query(ProviderQuery(modelSearch = search, scope = scope))
        }.flatMap { it }
        currentCoroutineContext().ensureActive()
        if (generation.get() != stamp) return
        val canonical = providerCatalog(session.state.value)
        stateful.update {
            when (result) {
                is Result.Success -> DefaultModelUiState.Loaded(result.value.withCanonical(canonical))
                is Result.Failure -> when (this) {
                    is DefaultModelUiState.Loaded -> copy(error = result.error)
                    DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> DefaultModelUiState.Failed(result.error)
                }
            }
        }
    }

    suspend fun select(model: ModelRef): Result<Unit, String> = session.setDefault(model)
}
