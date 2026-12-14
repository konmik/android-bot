package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery

data class ProviderCachedQuery(val context: ProviderContext, val query: ProviderQuery, val catalog: ProviderCatalog)
data class ProviderCatalogData(
    val catalog: ProviderCatalog? = null,
    val sourceId: String? = null,
    val version: Long = 0L,
    val queries: List<ProviderCachedQuery> = emptyList(),
)

class ProviderCatalogRepository {
    private val mutableState = MutableStateFlow(ProviderCatalogData())
    val state = mutableState.asStateFlow()

    fun setActiveSource(sourceId: String) {
        mutableState.update { it.copy(sourceId = sourceId) }
    }

    fun acceptReply(sourceId: String, context: ProviderContext, query: ProviderQuery?, catalog: ProviderCatalog, version: Long): Result<ProviderCatalog, String> {
        val previous = mutableState.getAndUpdate { current ->
            if (current.sourceId != sourceId || current.version != version) current
            else if (query != null) current.copy(queries =
                (current.queries.filterNot { it.context == context && it.query == query } + ProviderCachedQuery(context, query, catalog)).takeLast(32))
            else {
                val same = current.catalog?.copy(refreshing = false, refreshError = null) == catalog.copy(refreshing = false, refreshError = null)
                current.copy(catalog = catalog, queries = if (same) current.queries else emptyList())
            }
        }
        if (previous.sourceId != sourceId) return Result.Failure("Provider settings stopped.")
        return if (query != null || previous.version == version) Result.Success(catalog)
        else previous.catalog?.let { Result.Success(it) } ?: Result.Failure("Provider settings stopped.")
    }

    fun reuseCachedQuery(context: ProviderContext, query: ProviderQuery): ProviderCatalog? {
        val previous = mutableState.getAndUpdate { current ->
            val cached = current.queries.firstOrNull { it.context == context && it.query == query } ?: return@getAndUpdate current
            current.copy(queries = current.queries.filterNot { it == cached } + cached)
        }
        val cached = previous.queries.firstOrNull { it.context == context && it.query == query } ?: return null
        return cached.catalog.copy(refreshing = previous.catalog?.refreshing == true,
            refreshError = previous.catalog?.refreshError)
    }

    fun publishReply(sourceId: String, catalog: ProviderCatalog) {
        mutableState.update { current ->
            if (current.sourceId != sourceId) current
            else {
                val same = current.catalog?.copy(refreshing = false, refreshError = null) == catalog.copy(refreshing = false, refreshError = null)
                current.copy(catalog = catalog, queries = if (same) current.queries else emptyList())
            }
        }
    }

    fun cacheQuery(context: ProviderContext, query: ProviderQuery, catalog: ProviderCatalog, version: Long) {
        mutableState.update { current ->
            if (current.version != version) current
            else current.copy(queries = (current.queries.filterNot { it.context == context && it.query == query } + ProviderCachedQuery(context, query, catalog)).takeLast(32))
        }
    }

    fun publish(catalog: ProviderCatalog) {
        mutableState.update { current ->
            val same = current.catalog?.copy(refreshing = false, refreshError = null) == catalog.copy(refreshing = false, refreshError = null)
            current.copy(catalog = catalog, version = current.version + 1,
                queries = if (same) current.queries else emptyList())
        }
    }

    fun markDisconnected(message: String) {
        mutableState.update { current ->
            val catalog = current.catalog
            current.copy(sourceId = null, catalog = catalog?.copy(refreshing = false,
                refreshError = if (catalog.refreshing) message else catalog.refreshError, connectedDraftId = null))
        }
    }
}
