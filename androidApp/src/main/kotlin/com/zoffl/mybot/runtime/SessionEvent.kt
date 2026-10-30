package com.zoffl.mybot.runtime

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.PiActivity
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import com.zoffl.mybot.settings.ModelRef
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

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
)

val SessionEvent.hasNativeState: Boolean
    get() = type == "snapshot" || type == "response" && success && command in setOf("get_state", "get_messages", "load_history")

data class PromptTurnState(val unacceptedPrompt: ChatPrompt? = null, val complete: Boolean = false)

class PromptTurn(private val id: String, initialState: ChatState, private val prompt: ChatPrompt? = null) {
    private data class NativeStatus(val phase: ChatPhase, val activity: PiActivity, val activityMessage: String?, val busy: Boolean) {
        constructor(state: ChatState) : this(state.phase, state.activity, state.activityMessage, state.agentBusy)
        fun restore(state: ChatState) = state.copy(phase = phase, activity = activity, activityMessage = activityMessage, agentBusy = busy)
    }

    private val previousUsers = initialState.messages.filter { it.role == ChatRole.User }.map { it.id }.toSet()
    private var pendingMessage = prompt?.let {
        ChatMessage(ChatRole.User, buildList {
            if (it.text.isNotBlank()) add(ChatContent.Text(it.text))
            addAll(it.images.map { image -> ChatContent.Image(image) })
        }, id = "pending:$id")
    }
    private var nativeStatus = NativeStatus(initialState)
    private var accepted = false
    private val mutableState = MutableStateFlow(PromptTurnState(unacceptedPrompt = prompt))
    val state = mutableState.asStateFlow()

    fun start(state: ChatState): ChatState = state.copy(
        phase = ChatPhase.Responding,
        messages = state.messages + listOfNotNull(pendingMessage),
        error = null,
        rejectedPrompt = null,
    )

    fun failure(state: ChatState): ChatState = if (accepted) state else state.copy(
        messages = state.messages.filterNot { it.id == "pending:$id" },
        rejectedPrompt = prompt ?: state.rejectedPrompt,
    )

    fun receive(state: ChatState, event: SessionEvent): ChatState {
        val response = event.type == "response" && event.command == "prompt" && event.id == id
        val received = state.copy(messages = state.messages.filterNot { it.id == "pending:$id" }).receive(event)
        val hasNativePrompt = received.messages.lastOrNull { it.role == ChatRole.User }
            ?.let { it.id != null && it.id !in previousUsers } == true
        if (hasNativePrompt || response && (!event.success || event.data?.disposition == "handled")) pendingMessage = null
        if (event.hasNativeState) nativeStatus = NativeStatus(received)
        val next = when {
            response && !event.success -> nativeStatus.restore(received).copy(rejectedPrompt = prompt)
            response && event.data?.disposition == "handled" -> nativeStatus.restore(received)
            else -> received
        }
        if (response && event.success) accepted = true
        val complete = next.phase == ChatPhase.Failed || response && (!event.success || event.data?.disposition == "handled") ||
            accepted && event.type == "snapshot" && !event.data!!.isStreaming && !event.data.isBusy &&
            hasNativePrompt
        mutableState.value = PromptTurnState(if (accepted) null else prompt, complete)
        return next.copy(
            phase = if (!complete && next.phase == ChatPhase.Ready) ChatPhase.Responding else next.phase,
            messages = next.messages + listOfNotNull(pendingMessage),
        )
    }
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
