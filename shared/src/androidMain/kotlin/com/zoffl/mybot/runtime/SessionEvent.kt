package com.zoffl.mybot.runtime

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer

@Serializable
internal data class SessionEvent(
    val type: String = "",
    val command: String = "",
    val success: Boolean = false,
    val error: String? = null,
    val message: SessionMessage? = null,
    val data: SessionResponseData? = null,
    val assistantMessageEvent: SessionContent? = null,
    val reason: String? = null,
    val attempt: Int = 0,
    val maxAttempts: Int = 0,
    val delayMs: Long = 0,
    val level: String? = null,
    val source: String? = null,
)

@Serializable
internal data class SessionResponseData(
    val messages: List<SessionMessage> = emptyList(),
    val disposition: String? = null,
    val thinkingLevel: String? = null,
    val isStreaming: Boolean = false,
    val activity: String? = null,
    val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false,
)

@Serializable
internal data class SessionMessage(
    val role: String = "",
    @Serializable(with = SessionContentSerializer::class)
    val content: List<SessionContent> = emptyList(),
    val errorMessage: String? = null,
    val toolCallId: String? = null,
    val id: String? = null,
)

@Serializable
internal data class SessionContent(
    val type: String = "",
    val text: String? = null,
    val id: String? = null,
    val delta: String? = null,
)

private object SessionContentSerializer : JsonTransformingSerializer<List<SessionContent>>(
    ListSerializer(SessionContent.serializer()),
) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        is JsonPrimitive -> if (element.isString) {
            JsonArray(listOf(Json.encodeToJsonElement(SessionContent.serializer(), SessionContent("text", element.content))))
        } else JsonArray(emptyList())
        is JsonArray -> JsonArray(element.filterIsInstance<JsonObject>())
        else -> JsonArray(emptyList())
    }
}
