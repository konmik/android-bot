package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.PiActivity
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
    val id: String? = null,
    val type: String = "",
    val command: String = "",
    val success: Boolean = false,
    val error: String? = null,
    val message: SessionMessage? = null,
    val data: SessionResponseData? = null,
    val assistantMessageEvent: SessionContent? = null,
    val reason: String? = null,
    val attempt: Int = 0,
    val maxAttempts: Int? = null,
    val delayMs: Long = 0,
    val level: String? = null,
    val source: String? = null,
)

internal class PromptTurn(val id: String, initialState: ChatState, private val prompt: ChatPrompt? = null) {
    private val previousUsers = initialState.messages.filter { it.role == ChatRole.User }.map { it.id }.toSet()
    private var accepted = false
    val unacceptedPrompt: ChatPrompt?
        get() = if (accepted) null else prompt
    var complete = false
        private set

    fun receive(state: ChatState, event: SessionEvent): ChatState {
        val response = event.type == "response" && event.command == "prompt" && event.id == id
        val received = state.receive(event)
        val next = if (response && !event.success) received.copy(rejectedPrompt = prompt) else received
        if (response && event.success) accepted = true
        complete = next.phase == ChatPhase.Failed || response && (!event.success || event.data?.disposition == "handled") ||
            accepted && event.type == "snapshot" && !requireNotNull(event.data).isStreaming && !event.data.isBusy &&
            next.messages.any { it.role == ChatRole.User && it.id != null && it.id !in previousUsers }
        return if (!complete && next.phase == ChatPhase.Ready) {
            next.copy(phase = ChatPhase.Responding, activity = PiActivity.Working)
        } else next
    }
}

@Serializable
internal data class SessionResponseData(
    val model: com.zoffl.mybot.settings.ModelRef? = null,
    val messages: List<SessionMessage> = emptyList(),
    val disposition: String? = null,
    val thinkingLevel: String? = null,
    val isStreaming: Boolean = false,
    val isBusy: Boolean = false,
    val activity: String? = null,
    val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false,
)

@Serializable
internal data class SessionMessage(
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
internal data class SessionContent(
    val type: String,
    val text: String? = null,
    val id: String? = null,
    val delta: String? = null,
    val path: String? = null,
    val mimeType: String? = null,
    val name: String? = null,
    val toolName: String? = null,
    val arguments: JsonObject? = null,
    val contentIndex: Int? = null,
    val toolCall: SessionContent? = null,
)

private object SessionContentSerializer : JsonTransformingSerializer<List<SessionContent>>(
    ListSerializer(SessionContent.serializer()),
) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        is JsonPrimitive -> {
            require(element.isString) { "Pi supplied unsupported message content." }
            JsonArray(listOf(Json.encodeToJsonElement(SessionContent.serializer(), SessionContent("text", element.content))))
        }
        is JsonArray -> {
            require(element.all { it is JsonObject }) { "Pi supplied unsupported message content." }
            element
        }
        else -> error("Pi supplied unsupported message content.")
    }
}
