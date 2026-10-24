package com.zoffl.mybot.chat

import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
        val maxAttempts: Int?,
        val delayMs: Long,
        val startedAt: TimeMark = TimeSource.Monotonic.markNow(),
    ) : PiActivity {
        val remainingSeconds: Long
            get() {
                val remaining = (delayMs.milliseconds - startedAt.elapsedNow()).coerceAtLeast(Duration.ZERO)
                val seconds = remaining.inWholeSeconds
                return seconds + if (remaining > seconds.seconds) 1 else 0
            }
    }
}

enum class ChatRole { User, Assistant, Tool }

data class ChatImage(val path: String, val mimeType: String)

data class ChatPrompt(val text: String, val images: List<ChatImage>)

sealed interface ChatContent {
    data class Image(val image: ChatImage) : ChatContent
    data class Text(val text: String) : ChatContent
    data class ToolCall(val id: String, val name: String = "", val arguments: String = "") : ChatContent
}

data class ChatMessage(
    val role: ChatRole,
    val content: List<ChatContent>,
    val toolCallId: String? = null,
    val id: String? = null,
    val toolName: String? = null,
    val isError: Boolean = false,
) {
    constructor(role: ChatRole, text: String) : this(role, listOf(ChatContent.Text(text)))

    val text: String
        get() = content.filterIsInstance<ChatContent.Text>().joinToString("\n") { it.text }
}

enum class ChatToolStatus { Running, Complete, Failed }

data class ChatTool(
    val id: String,
    val name: String,
    val arguments: String,
    val output: String? = null,
    val images: List<ChatImage> = emptyList(),
    val status: ChatToolStatus = ChatToolStatus.Running,
)

sealed interface ChatRow {
    data class Image(val role: ChatRole, val image: ChatImage) : ChatRow
    data class Message(val role: ChatRole, val text: String) : ChatRow
    data class Tools(val tools: List<ChatTool>) : ChatRow {
        val count: Int get() = tools.size
    }
}

data class ChatItem(val key: String, val row: ChatRow)

data class ChatState(
    val model: com.zoffl.mybot.settings.ModelRef? = null,
    val selectingModel: Boolean = false,
    val phase: ChatPhase = ChatPhase.Starting,
    val agentBusy: Boolean = false,
    val messages: List<ChatMessage> = emptyList(),
    val error: String? = null,
    val activity: PiActivity = PiActivity.Idle,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val requiresDeviceControlAccess: Boolean = false,
    val sessionId: String? = null,
    val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
    val rejectedPrompt: ChatPrompt? = null,
) {
    val rows: List<ChatRow>
        get() = items.map { it.row }

    val items: List<ChatItem>
        get() = buildList {
            val calls = messages.flatMap { it.content.filterIsInstance<ChatContent.ToolCall>() }.associateBy { it.id }
            val results = messages.filter { it.role == ChatRole.Tool && it.toolCallId != null }.associateBy { it.toolCallId }
            val shown = mutableSetOf<String>()
            fun tool(call: ChatContent.ToolCall?, result: ChatMessage?, key: String) {
                val id = call?.id ?: result?.toolCallId ?: key
                if (!shown.add(id)) return
                val entry = ChatTool(
                    id = id,
                    name = call?.name?.takeIf { it.isNotBlank() } ?: result?.toolName.orEmpty(),
                    arguments = call?.arguments.orEmpty(),
                    output = result?.text,
                    images = result?.content?.filterIsInstance<ChatContent.Image>()?.map { it.image }.orEmpty(),
                    status = when {
                        result == null -> ChatToolStatus.Running
                        result.isError -> ChatToolStatus.Failed
                        else -> ChatToolStatus.Complete
                    },
                )
                val last = lastOrNull()
                val tools = last?.row as? ChatRow.Tools
                if (last != null && tools != null) this[lastIndex] = last.copy(row = tools.copy(tools = tools.tools + entry))
                else add(ChatItem(key, ChatRow.Tools(listOf(entry))))
            }
            for ((messageIndex, message) in messages.withIndex()) {
                val messageKey = message.id?.let { "message:$it" } ?: "local:$messageIndex"
                if (message.role == ChatRole.Tool) {
                    if (message.toolCallId !in calls) tool(null, results[message.toolCallId] ?: message, "$messageKey:tool:0")
                    continue
                }
                val text = mutableListOf<String>()
                var textIndex = 0
                fun flushText() {
                    val body = text.joinToString("\n")
                    if (text.isNotEmpty() && (message.role != ChatRole.Assistant || body.isNotBlank())) {
                        add(ChatItem("$messageKey:text:$textIndex", ChatRow.Message(message.role, body)))
                    }
                    text.clear()
                }
                for ((blockIndex, block) in message.content.withIndex()) {
                    when (block) {
                        is ChatContent.Text -> {
                            if (text.isEmpty()) textIndex = blockIndex
                            text.add(block.text)
                        }
                        is ChatContent.Image -> {
                            flushText()
                            add(ChatItem("$messageKey:image:$blockIndex", ChatRow.Image(message.role, block.image)))
                        }
                        is ChatContent.ToolCall -> {
                            flushText()
                            tool(calls[block.id], results[block.id], "$messageKey:tool:$blockIndex")
                        }
                    }
                }
                if (text.isNotEmpty()) flushText()
            }
        }
}
