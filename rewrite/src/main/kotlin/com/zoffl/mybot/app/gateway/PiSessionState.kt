package com.zoffl.mybot.app.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

data class PiSessionState(
    val sessionId: String,
    val messages: List<PiMessage> = emptyList(),
    val streamingMessage: PiMessage? = null,
    val isBusy: Boolean = false,
    val prompt: PiPromptState? = null,
)

@Serializable
sealed interface PiPromptState {
    @Serializable
    @SerialName("running")
    data class Running(val id: String) : PiPromptState

    @Serializable
    @SerialName("stopping")
    data class Stopping(val id: String) : PiPromptState

    @Serializable
    @SerialName("finished")
    data class Finished(val id: String, val error: String? = null) : PiPromptState
}

sealed interface PiMessageRole {
    data object User : PiMessageRole
    data object Assistant : PiMessageRole
    data object System : PiMessageRole
    data class ToolResult(val toolName: String?) : PiMessageRole
    data object Other : PiMessageRole
}

sealed interface PiMessagePart {
    data class Text(val text: String) : PiMessagePart
    data class ToolCall(val name: String) : PiMessagePart
    data object Image : PiMessagePart
}

data class PiMessage(
    val role: PiMessageRole,
    val parts: List<PiMessagePart>,
    val errorMessage: String? = null,
)

sealed interface PiEvent {
    data class SessionUpdated(val workingDirectory: String, val session: PiSessionState) : PiEvent
    data class StreamingMessageUpdated(
        val workingDirectory: String,
        val sessionId: String,
        val message: PiMessage,
    ) : PiEvent
}
