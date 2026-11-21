package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.CompletedAssistantMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import com.zoffl.mybot.gateway.settings.ModelRef

@Serializable
data class SessionEvent(
    val id: String? = null,
    val type: String = "",
    val command: String = "",
    val success: Boolean = false,
    val error: String? = null,
    val data: SessionResponseData? = null,
    val reason: String? = null,
    val attempt: Int = 0,
    val maxAttempts: Int? = null,
    val delayMs: Long = 0,
    val pollAt: Long? = null,
    val toolName: String? = null,
)

enum class SessionOperation(val command: String, val control: ChatControl? = null) {
    State("get_state"), Messages("get_messages"), History("load_history"), Prompt("prompt"), Steer("steer"),
    Stop("abort", ChatControl.Stop), Clear("clear", ChatControl.Clear),
}

val SessionEvent.operation: SessionOperation?
    get() = if (type == "response") SessionOperation.entries.firstOrNull { it.command == command } else null

val SessionEvent.isSnapshot: Boolean get() = type == "snapshot"

val SessionEvent.isRejected: Boolean get() = type == "response" && !success

val SessionEvent.isFatal: Boolean get() = type == "fatal"

val SessionEvent.hasNativeState: Boolean
    get() = isSnapshot || success && when (operation) {
        SessionOperation.State, SessionOperation.Messages, SessionOperation.History, SessionOperation.Stop, SessionOperation.Clear -> true
        else -> false
    }

@Serializable
data class SessionResponseData(
    val model: ModelRef? = null,
    val messages: List<SessionMessage> = emptyList(),
    val disposition: String? = null,
    val thinkingLevel: String? = null,
    val isStreaming: Boolean = false,
    val isBusy: Boolean = false,
    val activity: String? = null,
    val activityMessage: String? = null,
    val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
    val modelName: String? = null,
)

@Serializable
data class SessionMessage(
    val role: String,
    @Serializable(with = SessionContentSerializer::class)
    val content: List<SessionContent>,
    val errorMessage: String? = null,
    val toolCallId: String? = null,
    val id: String? = null,
    val toolName: String? = null,
    val isError: Boolean = false,
)

@Serializable
data class SessionContent(
    val type: String,
    val text: String? = null,
    val id: String? = null,
    val path: String? = null,
    val mimeType: String? = null,
    val name: String? = null,
    val arguments: JsonObject? = null,
)

private object SessionContentSerializer : JsonTransformingSerializer<List<SessionContent>>(
    ListSerializer(SessionContent.serializer()),
) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        is JsonPrimitive -> {
            if (!element.isString) throw SerializationException("${BuildConfig.APP_NAME} supplied unsupported message content.")
            JsonArray(listOf(Json.encodeToJsonElement(SessionContent.serializer(), SessionContent("text", element.content))))
        }
        is JsonArray -> {
            if (element.any { it !is JsonObject }) throw SerializationException("${BuildConfig.APP_NAME} supplied unsupported message content.")
            element
        }
        else -> throw SerializationException("${BuildConfig.APP_NAME} supplied unsupported message content.")
    }
}
