package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.gateway.settings.ProviderHostGateway
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderSessionCoordinator
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class ProviderTestClient(
    context: suspend () -> Result<ProviderContext, String>,
    deviceControl: AndroidDeviceControl,
    ioDispatcher: CoroutineDispatcher,
    host: ProviderHostGateway,
) {
    val visibility = AppVisibility(mockDispatchers())
    val coordinator = ProviderSessionCoordinator(
        deviceControl,
        mockDispatchers(ioDispatcher),
        host,
        mockk<ProjectChats> { coEvery { providerContext() } coAnswers { context() } },
        ProjectLock(mockDispatchers()),
        visibility,
    )
    val authentication = ProviderAuthentication(
        coordinator,
        host,
        mockDispatchers(io = ioDispatcher, main = Dispatchers.Unconfined, mainImmediate = Dispatchers.Unconfined),
    )
    private val client = ProviderModelsClient(
        coordinator,
        mockDispatchers(io = ioDispatcher, main = Dispatchers.Unconfined, mainImmediate = Dispatchers.Unconfined),
    )
    val state = client.state
    suspend fun load() = client.load()
    suspend fun query(query: ProviderQuery) = client.query(query)
    suspend fun refresh() = client.refresh()
    suspend fun setDefault(model: ModelRef) = client.setDefault(model)
    suspend fun signIn(provider: String, method: String) = authentication.signIn(provider, method)
    fun respond(value: String) = authentication.respond(value)
    fun setUiVisible(visible: Boolean) = visibility.setVisible(visible)
    suspend fun close() = client.close()
}

fun AvailableModel.toWireJson(): JsonObject = buildJsonObject {
    put("provider", provider)
    put("modelId", modelId)
    put("name", name)
}

fun ProviderCatalog.toWireJson(): JsonObject = buildJsonObject {
    putJsonArray("providers") {
        providers.forEach { p ->
            add(buildJsonObject {
                put("id", p.id)
                put("name", p.name)
                put("configured", p.configured)
                putJsonArray("methods") {
                    p.methods.forEach { m ->
                        add(buildJsonObject {
                            put("id", m.id); put("name", m.name); put("status", m.status)
                            put("interactive", m.interactive); put("configured", m.configured)
                        })
                    }
                }
                if (p.status == null) put("status", JsonNull) else put("status", p.status)
            })
        }
    }
    put("models", JsonArray(models.map { it.toWireJson() }))
    if (defaultModel == null) put("defaultModel", JsonNull) else putJsonObject("defaultModel") {
        put("provider", defaultModel.provider); put("modelId", defaultModel.modelId)
    }
    put("displayModels", JsonArray(displayModels.map { it.toWireJson() }))
    put("providerMatches", JsonArray(providerMatches.map(::JsonPrimitive)))
    put("scope", scope)
    put("hasScopes", hasScopes)
    put("diagnostics", JsonArray(diagnostics.map(::JsonPrimitive)))
    put("refreshing", refreshing)
    refreshError?.let { put("refreshError", it) }
    selectionError?.let { put("selectionError", it) }
    connectedDraftId?.let { put("connectedDraftId", it) }
}

fun AuthPrompt.toWireJson(id: String): JsonObject = buildJsonObject {
    put("id", id)
    when (this@toWireJson) {
        is AuthPrompt.Select -> {
            put("type", "select")
            put("message", message)
            putJsonArray("options") {
                options.forEach { add(buildJsonObject { put("id", it.id); put("label", it.label) }) }
            }
        }
        is AuthPrompt.Input -> {
            put(
                "type",
                when (kind) {
                    AuthInputKind.Secret -> "secret"
                    AuthInputKind.ManualCode -> "manual_code"
                    AuthInputKind.Text -> "text"
                },
            )
            put("message", message)
            placeholder?.let { put("placeholder", it) }
            putJsonArray("options") {}
        }
    }
}
