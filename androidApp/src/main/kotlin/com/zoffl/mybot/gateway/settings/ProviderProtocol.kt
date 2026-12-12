package com.zoffl.mybot.gateway.settings

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentSessionId
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.primitive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

sealed interface ProviderEvent {
    data class Catalog(val value: ProviderCatalog) : ProviderEvent
    data class Reply(val id: String, val result: Result<ProviderCatalog, String>) : ProviderEvent
    data class Authentication(val requestId: String, val update: Result<ProviderAuthUpdate, String>) : ProviderEvent
}

sealed interface ProviderAuthUpdate {
    data class Prompt(val value: AuthPrompt) : ProviderAuthUpdate
    data class PromptClosed(val id: String) : ProviderAuthUpdate
    data class Progress(val message: String?, val url: String?, val type: String?, val userCode: String?) : ProviderAuthUpdate
}

fun decodeProviderEvent(frame: JsonObject): Result<ProviderEvent?, String> {
    return captureResult("Invalid provider settings event.") {
        when (val type = frame.primitive("type")?.content) {
            "fatal" -> return Result.Failure(frame.primitive("error")?.content ?: "Provider settings stopped.")
            "catalog" -> ProviderEvent.Catalog(appJson.decodeFromJsonElement(frame.getValue("data")))
            "response" -> {
                val id = frame.primitive("id")?.content ?: return@captureResult null
                val result = if ((frame["success"] as? JsonPrimitive)?.booleanOrNull == true) {
                    captureResult("Provider operation failed.") { appJson.decodeFromJsonElement<ProviderCatalog>(frame.getValue("data")) }
                } else Result.Failure(frame.primitive("error")?.content ?: "Provider operation failed.")
                ProviderEvent.Reply(id, result)
            }
            "auth_prompt", "auth_prompt_closed", "auth_event" -> {
                val request = frame.primitive("requestId")?.content ?: return@captureResult null
                ProviderEvent.Authentication(request, captureResult("Invalid provider authentication event.") {
                    when (type) {
                        "auth_prompt" -> ProviderAuthUpdate.Prompt(appJson.decodeFromJsonElement(frame.getValue("prompt")))
                        "auth_prompt_closed" -> ProviderAuthUpdate.PromptClosed(frame.getValue("promptId").jsonPrimitive.content)
                        else -> {
                            val event = frame.getValue("event").jsonObject
                            ProviderAuthUpdate.Progress(
                                event.primitive("message")?.content ?: event.primitive("instructions")?.content,
                                event.primitive("url")?.content ?: event.primitive("verificationUri")?.content
                                    ?: event["links"]?.jsonArray?.firstOrNull()?.jsonObject?.primitive("url")?.content,
                                event.primitive("type")?.content,
                                event.primitive("userCode")?.content,
                            )
                        }
                    }
                })
            }
            else -> null
        }
    }
}

sealed class ProviderOperation(val type: String) {
    data object GetCatalog : ProviderOperation("get_catalog")
    data class Query(val query: ProviderQuery) : ProviderOperation("query_catalog")
    data object Refresh : ProviderOperation("refresh_catalog")
    data class SetDefault(val model: ModelRef) : ProviderOperation("set_default")
    data class SetEffort(val model: ModelRef, val level: String) : ProviderOperation("set_model_effort")
    data class Login(val provider: String, val method: String, val draftId: String?) : ProviderOperation("login")
    data class SaveProvider(val draftId: String) : ProviderOperation("save_provider")
    data class DiscardProvider(val draftId: String) : ProviderOperation("discard_provider")
}

sealed interface ProviderCommand {
    data class Request(val id: String, val operation: ProviderOperation, val context: ProviderContext) : ProviderCommand
    data class CancelAuthentication(val requestId: String) : ProviderCommand
    data class AnswerAuthentication(val promptId: String, val answer: String) : ProviderCommand
}

fun encodeProviderCommand(command: ProviderCommand): JsonObject = when (command) {
    is ProviderCommand.Request -> buildJsonObject {
        val operation = command.operation
        put("id", command.id)
        put("type", operation.type)
        put("context", appJson.encodeToJsonElement(command.context))
        when (operation) {
            ProviderOperation.GetCatalog, ProviderOperation.Refresh -> Unit
            is ProviderOperation.Query -> put("query", appJson.encodeToJsonElement(operation.query))
            is ProviderOperation.SetDefault -> put("model", appJson.encodeToJsonElement(operation.model))
            is ProviderOperation.SetEffort -> {
                put("model", appJson.encodeToJsonElement(operation.model))
                put("level", operation.level)
            }
            is ProviderOperation.Login -> {
                put("provider", operation.provider)
                put("method", operation.method)
                operation.draftId?.let { put("draftId", it) }
            }
            is ProviderOperation.SaveProvider -> put("draftId", operation.draftId)
            is ProviderOperation.DiscardProvider -> put("draftId", operation.draftId)
        }
    }
    is ProviderCommand.CancelAuthentication -> buildJsonObject {
        put("type", "cancel_auth")
        put("requestId", command.requestId)
    }
    is ProviderCommand.AnswerAuthentication -> buildJsonObject {
        put("type", "auth_response")
        put("promptId", command.promptId)
        put("value", command.answer)
    }
}

class ProviderHostGateway(private val host: AgentHostGateway) {
    suspend fun open(id: String, cwd: String, owner: String, displayPolicy: DisplayPolicy): Result<AgentSessionId, String> =
        host.open(id, cwd, owner, displayPolicy, settings = true)

    fun send(id: AgentSessionId, command: ProviderCommand): Result<Unit, String> =
        host.send(id, encodeProviderCommand(command))

    fun events(id: AgentSessionId): Flow<Result<ProviderEvent, String>> = host.events(id).mapNotNull { frame ->
        when (val result = frame.flatMap(::decodeProviderEvent)) {
            is Result.Failure -> result
            is Result.Success -> result.value?.let { Result.Success(it) }
        }
    }

    fun close(id: AgentSessionId) = host.close(id)

    suspend fun awaitClosed(id: AgentSessionId): Result<Unit, String> = host.awaitClosed(id)
}
