package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatMessage
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.gateway.runtime.ChatToolCallDetails
import com.zoffl.mybot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.gateway.runtime.ScreenshotSize
import com.zoffl.mybot.gateway.runtime.ThinkingLevel
import com.zoffl.mybot.gateway.runtime.chatMessageText
import com.zoffl.mybot.gateway.settings.ModelRef

enum class ChatPhase { NotStarted, Starting, Ready, Responding, Finishing, Failed }

enum class ChatToolStatus { Running, Complete, Failed }

data class ChatTool(
    val id: String,
    val name: String,
    val arguments: String,
    val output: String? = null,
    val images: List<ChatImage> = emptyList(),
    val status: ChatToolStatus = ChatToolStatus.Running,
    val details: ChatToolCallDetails? = null,
    val screenshotSize: ScreenshotSize? = null,
)

sealed interface ChatRow {
    data class Image(val role: ChatRole, val image: ChatImage) : ChatRow
    data class Message(val role: ChatRole, val text: String) : ChatRow
    data class Tools(val tools: List<ChatTool>) : ChatRow
}

data class ChatItem(val key: String, val row: ChatRow)

data class ChatConversationData(
    val model: ModelRef? = null,
    val modelName: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val activity: PiActivity = PiActivity.Idle,
    val activityMessage: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val requiresDeviceControlAccess: Boolean = false,
    val cwd: String? = null,
    val historyCursor: String? = null,
    val historyPageRevision: Long = 0,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
    val agentBusy: Boolean = false,
    val error: String? = null,
)

sealed interface ChatState {
    data class NotStarted(val data: ChatConversationData = ChatConversationData()) : ChatState
    data class Starting(val data: ChatConversationData = ChatConversationData()) : ChatState
    data class Ready(val data: ChatConversationData = ChatConversationData()) : ChatState
    data class Responding(val data: ChatConversationData = ChatConversationData(), val stopping: Boolean = false) : ChatState
    data class Clearing(val data: ChatConversationData = ChatConversationData()) : ChatState
    data class Finishing(val data: ChatConversationData = ChatConversationData()) : ChatState
    data class Failed(val data: ChatConversationData = ChatConversationData(), val message: String) : ChatState
}

val ChatState.data: ChatConversationData
    get() = when (this) {
        is ChatState.NotStarted -> data
        is ChatState.Starting -> data
        is ChatState.Ready -> data
        is ChatState.Responding -> data
        is ChatState.Clearing -> data
        is ChatState.Finishing -> data
        is ChatState.Failed -> data
    }

fun ChatState.withData(next: ChatConversationData): ChatState = when (this) {
    is ChatState.NotStarted -> copy(data = next)
    is ChatState.Starting -> copy(data = next)
    is ChatState.Ready -> copy(data = next)
    is ChatState.Responding -> copy(data = next)
    is ChatState.Clearing -> copy(data = next)
    is ChatState.Finishing -> copy(data = next)
    is ChatState.Failed -> copy(data = next)
}

fun chatPhaseOf(state: ChatState): ChatPhase = when (state) {
    is ChatState.NotStarted -> ChatPhase.NotStarted
    is ChatState.Starting -> ChatPhase.Starting
    is ChatState.Ready -> ChatPhase.Ready
    is ChatState.Responding, is ChatState.Clearing -> ChatPhase.Responding
    is ChatState.Finishing -> ChatPhase.Finishing
    is ChatState.Failed -> ChatPhase.Failed
}

fun List<ChatMessage>.toChatItems(): List<ChatItem> = buildList {
    val messages = this@toChatItems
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
            output = result?.let(::chatMessageText),
            images = result?.content?.filterIsInstance<ChatContent.Image>()?.map { it.image }.orEmpty(),
            status = when {
                result == null -> ChatToolStatus.Running
                result.isError -> ChatToolStatus.Failed
                else -> ChatToolStatus.Complete
            },
            details = call?.details,
            screenshotSize = result?.screenshotSize,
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
