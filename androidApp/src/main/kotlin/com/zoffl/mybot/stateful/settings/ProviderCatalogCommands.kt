package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.stateful.projects.ProjectChats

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
    private val sessions: ProjectChats,
    private val worker: ProviderWorker,
) {
    suspend fun getCatalog(): Result<ProviderCatalog, String> = worker.execute(sessions, "get_catalog")
    suspend fun query(query: ProviderQuery): Result<ProviderCatalog, String> = worker.execute(sessions,
        "query_catalog", buildJsonObject { put("query", appJson.encodeToJsonElement(query)) }, query)
    suspend fun refresh(): Result<Unit, String> = worker.execute(sessions, "refresh_catalog").map { }
    suspend fun setDefault(model: ModelRef): Result<Unit, String> = worker.execute(sessions,
        "set_default", buildJsonObject { put("model", appJson.encodeToJsonElement(model)) }).map { }
    suspend fun setModelEffort(model: ModelRef, level: String): Result<Unit, String> = worker.execute(sessions,
        "set_model_effort", buildJsonObject { put("model", appJson.encodeToJsonElement(model)); put("level", level) }).map { }
    suspend fun signIn(provider: String, method: String, interaction: AuthenticationInteraction): Result<Unit, String> =
        worker.execute(sessions, "login", buildJsonObject { put("provider", provider); put("method", method) }, interaction = interaction).map { }
}
