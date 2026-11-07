package com.zoffl.mybot.stateful.chat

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
) {
    val terminal: Boolean get() = status is ConversationStatus.Failed || status == ConversationStatus.Closed
}

fun ConversationState.withDeviceLease(device: ConversationDeviceLeaseState): ConversationState = copy(
    chat = chat.copy(requiresDeviceControlAccess = !terminal && device.requiresAccess),
)
