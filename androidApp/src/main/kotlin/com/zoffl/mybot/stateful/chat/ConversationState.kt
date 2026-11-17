package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.util.Result

sealed interface ConversationStatus {
    data object Starting : ConversationStatus
    data object Active : ConversationStatus
    data class Failed(val error: String) : ConversationStatus
    data object Closed : ConversationStatus
}

data class SteeringSubmission(val requestId: String, val prompt: ChatPrompt)

data class ConversationState(
    val chat: ChatState = ChatState(),
    val status: ConversationStatus = ConversationStatus.Starting,
    val submission: ConversationSubmission? = null,
    val steering: SteeringSubmission? = null,
    val lastSubmittedPromptId: String? = null,
    val resourcesClosed: Boolean = false,
    val closure: Result<Unit, String> = Result.Success(Unit),
) {
    val terminal: Boolean get() = status is ConversationStatus.Failed || status == ConversationStatus.Closed
}

