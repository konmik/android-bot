package com.zoffl.mybot.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject

class ProviderCatalogCommands(
    private val context: suspend () -> Result<ProviderContext, String>,
    private val catalogs: ProviderCatalogRepository,
    private val worker: ProviderWorker,
) {
    suspend fun request(type: String, fields: JsonObject = JsonObject(emptyMap()), query: ProviderQuery? = null, login: ProviderLoginAttempt? = null): Result<ProviderCatalog, String> = worker.withRequest {
        currentCoroutineContext().ensureActive()
        if (worker.state.value.connection == ProviderConnectionStatus.Closed) return@withRequest Result.Failure("Provider settings are closed.")
        val requestContext = context().getOrElse { return@withRequest Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        if (worker.state.value.connection == ProviderConnectionStatus.Closed) return@withRequest Result.Failure("Provider settings are closed.")
        if (query != null) catalogs.cached(requestContext, query)?.let { return@withRequest Result.Success(it) }
        val version = catalogs.state.value.version
        val reply = worker.request(requestContext, type, fields, if (login == null) 60_000 else 600_000, login).getOrElse { return@withRequest Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        val catalog = reply.catalog
        val publish = {
            if (query != null) { catalogs.cache(requestContext, query, catalog, version); Result.Success(catalog) }
            else {
                catalogs.publish(catalog, version)
                catalogs.state.value.catalog?.let { Result.Success(it) } ?: Result.Failure("Provider settings stopped.")
            }
        }
        worker.commit(reply.connectionId) { if (login == null) publish() else login.commit(publish) }
    }
}
