package com.zoffl.mybot.app.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PiSessionState(
    val sessionId: String,
    val sessionName: String? = null,
    val sessionFile: String? = null,
    val messages: List<PiMessage> = emptyList(),
    val partial: PiMessage? = null,
    val busy: Boolean = false,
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

@Serializable
data class PiMessage(
    val role: String,
    val content: List<PiMessageContent>,
    val timestamp: Long? = null,
    val stopReason: String? = null,
    val errorMessage: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val isError: Boolean? = null,
)

@Serializable
data class PiMessageContent(
    val type: String,
    val text: String? = null,
    val thinking: String? = null,
    val id: String? = null,
    val name: String? = null,
    val mimeType: String? = null,
    val data: String? = null,
)

data class PiSessionsState(
    val byDirectory: Map<String, PiSessionState> = emptyMap(),
    val error: String? = null,
)
