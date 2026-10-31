package com.zoffl.mybot.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

data class ProviderCachedQuery(val context: ProviderContext, val query: ProviderQuery, val catalog: ProviderCatalog)
data class ProviderCatalogData(
    val catalog: ProviderCatalog? = null,
    val version: Long = 0L,
    val queries: List<ProviderCachedQuery> = emptyList(),
)

class ProviderCatalogRepository {
    private val mutableState = MutableStateFlow(ProviderCatalogData())
    val state = mutableState.asStateFlow()

    fun cached(context: ProviderContext, query: ProviderQuery): ProviderCatalog? {
        val previous = mutableState.getAndUpdate { current ->
            val cached = current.queries.firstOrNull { it.context == context && it.query == query } ?: return@getAndUpdate current
            current.copy(queries = current.queries.filterNot { it == cached } + cached)
        }
        val cached = previous.queries.firstOrNull { it.context == context && it.query == query } ?: return null
        return cached.catalog.copy(refreshing = previous.catalog?.refreshing == true,
            refreshError = previous.catalog?.refreshError)
    }

    fun cache(context: ProviderContext, query: ProviderQuery, catalog: ProviderCatalog, version: Long) {
        mutableState.update { current ->
            if (current.version != version) current else current.copy(queries =
                (current.queries.filterNot { it.context == context && it.query == query } + ProviderCachedQuery(context, query, catalog)).takeLast(32))
        }
    }

    fun publish(catalog: ProviderCatalog, version: Long? = null) {
        mutableState.update { current ->
            if (version != null && current.version != version) return@update current
            val same = current.catalog?.copy(refreshing = false, refreshError = null) == catalog.copy(refreshing = false, refreshError = null)
            current.copy(catalog = catalog, version = if (version == null) current.version + 1 else current.version,
                queries = if (same) current.queries else emptyList())
        }
    }

    fun disconnected(message: String) {
        mutableState.update { current ->
            val catalog = current.catalog ?: return@update current
            current.copy(catalog = catalog.copy(refreshing = false, refreshError = if (catalog.refreshing) message else catalog.refreshError))
        }
    }
}
