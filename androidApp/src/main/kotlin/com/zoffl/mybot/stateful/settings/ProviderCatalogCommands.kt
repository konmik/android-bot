package com.zoffl.mybot.stateful.settings


import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery

class ProviderCatalogCommands(
    private val worker: ProviderWorker,
) {
    suspend fun getCatalog(): Result<ProviderCatalog, String> = worker.execute("get_catalog")
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = worker.execute(
        "query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) }, query)
    suspend fun refresh(): Result<Unit, String> = worker.execute("refresh_catalog").map { }
    suspend fun setDefault(model: ModelRef): Result<Unit, String> = worker.execute(
        "set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) }).map { }
    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = worker.execute(
        "set_model_effort", buildJsonObject { put("model", appJson.encodeToJsonElement(model)); put("level", level) }).map { }
    suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction, draftId: String? = null): Result<Unit, String> =
        worker.execute("login", buildJsonObject {
            put("provider", provider)
            put("method", method)
            if (draftId != null) put("draftId", draftId)
        }, interaction = interaction).map { }

    suspend fun saveProvider(draftId: String): Result<Unit, String> = worker.execute(
        "save_provider", buildJsonObject { put("draftId", draftId) }).map { }

    suspend fun discardProvider(draftId: String): Result<Unit, String> = worker.execute(
        "discard_provider", buildJsonObject { put("draftId", draftId) }).map { }
}
