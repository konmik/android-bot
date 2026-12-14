package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderGateway
import com.zoffl.mybot.gateway.settings.ProviderGatewayReply
import com.zoffl.mybot.gateway.settings.ProviderOperation
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse

class ProviderCatalogCommands(
    private val gateway: ProviderGateway,
    private val catalogs: ProviderCatalogRepository,
) {
    suspend fun getCatalog(): Result<ProviderGatewayReply, String> = gateway.execute(ProviderOperation.GetCatalog)

    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> {
        val context = gateway.resolveContext().getOrElse { return Result.Failure(it) }
        catalogs.reuseCachedQuery(context, query)?.let { return Result.Success(it) }
        val version = catalogs.state.value.version
        val reply = gateway.execute(ProviderOperation.Query(query), context).getOrElse { return Result.Failure(it) }
        if (!reply.stale) catalogs.cacheQuery(context, query, reply.catalog, version)
        return Result.Success(reply.catalog)
    }

    suspend fun refresh(): Result<ProviderGatewayReply, String> = gateway.execute(ProviderOperation.Refresh)

    suspend fun setDefault(model: ModelRef): Result<ProviderGatewayReply, String> = gateway.execute(ProviderOperation.SetDefault(model))

    suspend fun setModelEffort(model: ModelRef, level: String): Result<ProviderGatewayReply, String> =
        gateway.execute(ProviderOperation.SetEffort(model, level))

    suspend fun saveProvider(draftId: String): Result<ProviderGatewayReply, String> = gateway.execute(ProviderOperation.SaveProvider(draftId))

    suspend fun discardProvider(draftId: String): Result<ProviderGatewayReply, String> = gateway.execute(ProviderOperation.DiscardProvider(draftId))
}
