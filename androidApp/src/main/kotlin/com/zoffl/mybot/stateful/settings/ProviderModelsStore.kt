package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow

data class CachedProviderQuery(
    val context: ProviderContext,
    val query: ProviderQuery,
    val catalog: ProviderCatalog,
)

data class ProviderModelsStoreState(
    val coord: ProviderCoordinatorState = ProviderCoordinatorState(),
    val loadError: String? = null,
    val closed: Boolean = false,
    val closeToken: String? = null,
    val localOperations: Int = 0,
    val cachedVersion: Long = 0L,
    val queries: List<CachedProviderQuery> = emptyList(),
)

class ProviderModelsStore(
    coordinator: ProviderSessionCoordinator,
    dispatchers: AppDispatchers,
) {
    private val stateful: Stateful<ProviderModelsStoreState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = ProviderModelsStoreState(
            coord = coordinator.state.value,
            cachedVersion = coordinator.state.value.catalogVersion,
        ),
        reduce = { nextCoord -> applyCoordinator(this, nextCoord) },
        combined = coordinator.state,
    )
    val state: StateFlow<ProviderModelsStoreState> = stateful.state

    fun syncCoordinator(nextCoord: ProviderCoordinatorState) {
        stateful.update { applyCoordinator(this, nextCoord) }
    }

    fun recordLoadResult(nextCoord: ProviderCoordinatorState, result: Result<Unit, String>) {
        stateful.update {
            val synced = applyCoordinator(this, nextCoord)
            when (result) {
                is Result.Success -> synced.copy(loadError = null)
                is Result.Failure -> synced.copy(loadError = if (synced.coord.catalog == null) result.error else null)
            }
        }
    }

    fun beginLocalOperation() {
        stateful.update { copy(localOperations = localOperations + 1) }
    }

    fun endLocalOperation() {
        stateful.update { copy(localOperations = (localOperations - 1).coerceAtLeast(0)) }
    }

    fun markClosed(): Boolean {
        val token = UUID.randomUUID().toString()
        stateful.update { if (closed) this else copy(closed = true, closeToken = token) }
        return state.value.closeToken == token
    }

    fun reuseCachedQuery(context: ProviderContext, query: ProviderQuery, projected: ProviderCatalog?): ProviderCatalog? {
        val snapshot = state.value
        val cached = snapshot.queries.firstOrNull { it.context == context && it.query == query } ?: return null
        stateful.update {
            if (cached in queries) copy(queries = queries.filterNot { it == cached } + cached) else this
        }
        val latest = projected ?: snapshot.coord.catalog
        return cached.catalog.copy(
            refreshing = latest?.refreshing == true,
            refreshError = latest?.refreshError,
        )
    }

    fun cacheQuery(context: ProviderContext, query: ProviderQuery, catalog: ProviderCatalog, version: Long) {
        stateful.update {
            if (cachedVersion != version) return@update this
            val next = (queries.filterNot { it.context == context && it.query == query } +
                CachedProviderQuery(context, query, catalog)).takeLast(32)
            copy(queries = next)
        }
    }

    private fun applyCoordinator(current: ProviderModelsStoreState, nextCoord: ProviderCoordinatorState): ProviderModelsStoreState {
        if (current.closed) return current
        val contentChanged = current.coord.catalog?.copy(refreshing = false, refreshError = null) !=
            nextCoord.catalog?.copy(refreshing = false, refreshError = null)
        return current.copy(
            coord = nextCoord,
            loadError = if (nextCoord.catalog != null) null else current.loadError,
            cachedVersion = nextCoord.catalogVersion,
            queries = if (contentChanged) emptyList() else current.queries,
        )
    }
}
