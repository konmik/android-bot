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
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface DefaultModelUiState {
    val queryId: String?
    val search: String
    val scope: String?
    val canonical: ProviderCatalog?

    data class Loading(
        override val queryId: String? = null,
        override val search: String = "",
        override val scope: String? = null,
        override val canonical: ProviderCatalog? = null,
    ) : DefaultModelUiState

    data class Loaded(
        val catalog: ProviderCatalog,
        val error: String? = null,
        override val queryId: String? = null,
        override val search: String = "",
        override val scope: String? = null,
        override val canonical: ProviderCatalog? = null,
    ) : DefaultModelUiState

    data class Failed(
        val error: String,
        override val queryId: String? = null,
        override val search: String = "",
        override val scope: String? = null,
        override val canonical: ProviderCatalog? = null,
    ) : DefaultModelUiState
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

private fun reduceDefaultModel(current: DefaultModelUiState, provider: ProviderState): DefaultModelUiState {
    val raw = providerCatalog(provider)
    val canonical = canonicalCatalog(provider)
    return when (current) {
        is DefaultModelUiState.Loading -> current.copy(canonical = canonical)
        is DefaultModelUiState.Loaded -> current.copy(
            catalog = if (raw != null) current.catalog.withCanonical(raw) else current.catalog,
            canonical = canonical,
        )
        is DefaultModelUiState.Failed -> current.copy(canonical = canonical)
    }
}

class DefaultModelViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val stateful: Stateful<DefaultModelUiState> = stateful(
        scope = viewModelScope,
        initial = reduceDefaultModel(DefaultModelUiState.Loading(), session.state.value),
        reduce = { provider -> reduceDefaultModel(this, provider) },
        combined = session.state,
    )
    val state: StateFlow<DefaultModelUiState> = stateful.state

    init {
        viewModelScope.launch {
            session.refresh().handleFailure { error ->
                stateful.update {
                    when (this) {
                        is DefaultModelUiState.Loaded -> copy(error = error)
                        is DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> DefaultModelUiState.Failed(error, queryId, search, scope, canonical)
                    }
                }
            }
        }
        viewModelScope.launch {
            var activeQuery: Job? = null
            state.map { it.canonical }.distinctUntilChanged().collect {
                activeQuery?.cancel()
                val current = state.value
                activeQuery = launch { query(current.search, current.scope) }
            }
        }
    }

    suspend fun query(search: String = "", scope: String? = null) {
        val stamp = UUID.randomUUID().toString()
        stateful.update {
            when (this) {
                is DefaultModelUiState.Loading -> copy(queryId = stamp, search = search, scope = scope)
                is DefaultModelUiState.Loaded -> copy(queryId = stamp, search = search, scope = scope)
                is DefaultModelUiState.Failed -> copy(queryId = stamp, search = search, scope = scope)
            }
        }
        val result = captureResult({ it.message ?: "Could not load model settings." }) {
            session.query(ProviderQuery(modelSearch = search, scope = scope))
        }.flatMap { it }
        currentCoroutineContext().ensureActive()
        val raw = providerCatalog(session.state.value)
        stateful.update {
            if (queryId != stamp) return@update this
            when (result) {
                is Result.Success -> DefaultModelUiState.Loaded(result.value.withCanonical(raw), queryId = queryId, search = this.search, scope = this.scope, canonical = canonical)
                is Result.Failure -> when (this) {
                    is DefaultModelUiState.Loaded -> copy(error = result.error)
                    is DefaultModelUiState.Loading, is DefaultModelUiState.Failed -> DefaultModelUiState.Failed(result.error, queryId, this.search, this.scope, canonical)
                }
            }
        }
    }

    suspend fun select(model: ModelRef): Result<Unit, String> = session.setDefault(model)
}
