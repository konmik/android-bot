package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import com.zoffl.mybot.serialization.appJson
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.gateway.settings.ProviderQuery

class ProviderCatalogCommands(
    private val resolveContext: suspend () -> Result<ProviderContext, String>,
    private val worker: ProviderWorker,
) {
    suspend fun getCatalog(): Result<ProviderCatalog, String> = worker.execute(resolveContext, "get_catalog")
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = worker.execute(resolveContext,
        "query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) }, query)
    suspend fun refresh(): Result<Unit, String> = worker.execute(resolveContext, "refresh_catalog").map { }
    suspend fun setDefault(model: ModelRef): Result<Unit, String> = worker.execute(resolveContext,
        "set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) }).map { }
    suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String> =
        worker.execute(resolveContext, "login", buildJsonObject { put("provider", provider); put("method", method) }, interaction = interaction).map { }
}
