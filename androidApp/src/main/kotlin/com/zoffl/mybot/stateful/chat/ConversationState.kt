package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.util.Result

sealed interface ConversationStatus {
    data object Starting : ConversationStatus
    data object Active : ConversationStatus
    data object Closing : ConversationStatus
    data class Closed(val result: Result<Unit, String>) : ConversationStatus
}

data class SteeringSubmission(val requestId: String, val prompt: ChatPrompt)

data class ConversationState(
    val chat: ChatState = ChatState(),
    val status: ConversationStatus = ConversationStatus.Starting,
    val submission: ConversationSubmission? = null,
    val steering: SteeringSubmission? = null,
    val lastSubmittedPromptId: String? = null,
    val controlId: String? = null,
) {
    val terminal: Boolean get() = status == ConversationStatus.Closing || status is ConversationStatus.Closed
}

