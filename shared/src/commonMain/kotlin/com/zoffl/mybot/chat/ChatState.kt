package com.zoffl.mybot.chat

import kotlin.time.TimeMark
import kotlin.time.TimeSource

enum class ChatPhase { Starting, Ready, Responding, Failed }

enum class ThinkingLevel { Off, Minimal, Low, Medium, High, Xhigh, Max }

enum class CompactionReason { Manual, Threshold, Overflow }

sealed interface PiActivity {
    data object Idle : PiActivity
    data object Working : PiActivity
    data object BranchSummary : PiActivity
    data class Compacting(val reason: CompactionReason) : PiActivity
    data class Retrying(
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Long,
        val startedAt: TimeMark = TimeSource.Monotonic.markNow(),
    ) : PiActivity {
        val remainingSeconds: Long
            get() = ((delayMs + 999) / 1000 - startedAt.elapsedNow().inWholeSeconds).coerceAtLeast(0)
    }
}

enum class ChatRole { User, Assistant, Tool }

sealed interface ChatContent {
    data class Text(val text: String) : ChatContent
    data class ToolCall(val id: String) : ChatContent
}

data class ChatMessage(
    val role: ChatRole,
    val content: List<ChatContent>,
    val toolCallId: String? = null,
) {
    constructor(role: ChatRole, text: String) : this(role, listOf(ChatContent.Text(text)))

    val text: String
        get() = content.filterIsInstance<ChatContent.Text>().joinToString("\n") { it.text }
}

sealed interface ChatRow {
    data class Message(val role: ChatRole, val text: String) : ChatRow
    data class Tools(val count: Int) : ChatRow
}

data class ChatState(
    val phase: ChatPhase = ChatPhase.Starting,
    val messages: List<ChatMessage> = emptyList(),
    val error: String? = null,
    val activity: PiActivity = PiActivity.Idle,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val requiresDeviceControlAccess: Boolean = false,
    val sessionId: String? = null,
) {
    val rows: List<ChatRow>
        get() = buildList {
            val calls = mutableSetOf<String>()
            fun tool(id: String?) {
                if (id != null && !calls.add(id)) return
                val last = lastOrNull()
                if (last is ChatRow.Tools) this[lastIndex] = last.copy(count = last.count + 1)
                else add(ChatRow.Tools(1))
            }
            for (message in messages) {
                if (message.role == ChatRole.Tool) {
                    tool(message.toolCallId)
                    continue
                }
                val text = mutableListOf<String>()
                fun flushText() {
                    val body = text.joinToString("\n")
                    if (message.role != ChatRole.Assistant || body.isNotBlank()) {
                        add(ChatRow.Message(message.role, body))
                    }
                    text.clear()
                }
                for (block in message.content) {
                    when (block) {
                        is ChatContent.Text -> text.add(block.text)
                        is ChatContent.ToolCall -> {
                            flushText()
                            tool(block.id)
                        }
                    }
                }
                if (text.isNotEmpty()) flushText()
            }
        }
}
