package com.zoffl.mybot.chat

data class ScheduledRun(
    val id: String,
    val taskName: String?,
    val cwd: String,
    val sessionId: String,
    val startedAt: String,
    val status: String,
    val startedLabel: String,
    val error: String? = null,
)

data class TranscriptPage(val messages: List<ChatMessage>, val before: Long? = null)

sealed interface BotConversation {
    data object Automatic : BotConversation
    data object Chat : BotConversation
    data class Run(val id: String) : BotConversation
}
