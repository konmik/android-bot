package com.zoffl.mybot.app.gateway.pi

data class PiSessionsSnapshot(
    val sessionsByDirectory: Map<String, PiSessionState> = emptyMap(),
    val connectionError: String? = null,
)

data class PiSessionState(
    val sessionId: String,
    val messages: List<PiMessage> = emptyList(),
    val isBusy: Boolean = false,
    val prompt: PiPromptState? = null,
)

sealed interface PiPromptState {
    data class Running(val id: String) : PiPromptState
    data class Stopping(val id: String) : PiPromptState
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
