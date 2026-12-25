package com.zoffl.android.bot.stateful.chat

import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.ChatToolCallDetails
import com.zoffl.android.bot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.ScreenshotSize
import com.zoffl.android.bot.gateway.runtime.ThinkingLevel
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.util.UiText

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
    val historyError: UiText? = null,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
    val agentBusy: Boolean = false,
    val error: UiText? = null,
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
    get() = activeDataOrNull(this) ?: inactiveData(this)

private fun activeDataOrNull(state: ChatState): ChatConversationData? = when (state) {
    is ChatState.Ready -> state.data
    is ChatState.Responding -> state.data
    is ChatState.Clearing -> state.data
    else -> null
}

private fun inactiveData(state: ChatState): ChatConversationData = when (state) {
    is ChatState.NotStarted -> state.data
    is ChatState.Starting -> state.data
    is ChatState.Finishing -> state.data
    is ChatState.Failed -> state.data
    else -> ChatConversationData()
}

fun ChatState.withData(next: ChatConversationData): ChatState =
    withActiveData(this, next) ?: withInactiveData(this, next)

private fun withActiveData(state: ChatState, next: ChatConversationData): ChatState? = when (state) {
    is ChatState.Ready -> state.copy(data = next)
    is ChatState.Responding -> state.copy(data = next)
    is ChatState.Clearing -> state.copy(data = next)
    else -> null
}

private fun withInactiveData(state: ChatState, next: ChatConversationData): ChatState = when (state) {
    is ChatState.NotStarted -> state.copy(data = next)
    is ChatState.Starting -> state.copy(data = next)
    is ChatState.Finishing -> state.copy(data = next)
    is ChatState.Failed -> state.copy(data = next)
    else -> state
}

fun chatPhaseOf(state: ChatState): ChatPhase =
    activeChatPhase(state) ?: otherChatPhase(state)

private fun activeChatPhase(state: ChatState): ChatPhase? = when (state) {
    is ChatState.Ready -> ChatPhase.Ready
    is ChatState.Responding, is ChatState.Clearing -> ChatPhase.Responding
    else -> null
}

private fun otherChatPhase(state: ChatState): ChatPhase = when (state) {
    is ChatState.NotStarted -> ChatPhase.NotStarted
    is ChatState.Starting -> ChatPhase.Starting
    is ChatState.Finishing -> ChatPhase.Finishing
    else -> ChatPhase.Failed
}

fun List<ChatMessage>.toChatItems(): List<ChatItem> {
    val accumulator = ChatItemAccumulator(indexToolCalls(this), indexToolResults(this))
    for (index in indices) {
        accumulator.addMessage(index, this[index])
    }
    return accumulator.items
}

private fun indexToolCalls(messages: List<ChatMessage>): Map<String, ChatContent.ToolCall> {
    val calls = LinkedHashMap<String, ChatContent.ToolCall>()
    for (message in messages) {
        indexMessageToolCalls(message.content, calls)
    }
    return calls
}

private fun indexMessageToolCalls(content: List<ChatContent>, target: MutableMap<String, ChatContent.ToolCall>) {
    for (block in content) {
        if (block is ChatContent.ToolCall) target[block.id] = block
    }
}

private fun indexToolResults(messages: List<ChatMessage>): Map<String?, ChatMessage> {
    val results = LinkedHashMap<String?, ChatMessage>()
    for (message in messages) {
        if (message.role == ChatRole.Tool && message.toolCallId != null) {
            results[message.toolCallId] = message
        }
    }
    return results
}

private fun messageKeyOf(message: ChatMessage, index: Int): String =
    if (message.id != null) "message:${message.id}" else "local:$index"

private fun toolId(call: ChatContent.ToolCall?, result: ChatMessage?, key: String): String {
    if (call != null) return call.id
    return if (result != null && result.toolCallId != null) result.toolCallId else key
}

private fun nonBlankOrNull(value: String?): String? =
    if (value != null && value.isNotBlank()) value else null

private fun resultToolName(result: ChatMessage?): String {
    val name = if (result != null) result.toolName else null
    return name ?: ""
}

private fun toolName(call: ChatContent.ToolCall?, result: ChatMessage?): String {
    val fromCall = nonBlankOrNull(if (call != null) call.name else null)
    if (fromCall != null) return fromCall
    return resultToolName(result)
}

private fun callArguments(call: ChatContent.ToolCall?): String = if (call != null) call.arguments else ""

private fun callDetails(call: ChatContent.ToolCall?): ChatToolCallDetails? = if (call != null) call.details else null

private fun resultOutput(result: ChatMessage?): String? = if (result != null) chatMessageText(result) else null

private fun resultScreenshotSize(result: ChatMessage?): ScreenshotSize? = if (result != null) result.screenshotSize else null

private fun toolImages(result: ChatMessage?): List<ChatImage> {
    if (result == null) return emptyList()
    val images = mutableListOf<ChatImage>()
    for (block in result.content) {
        if (block is ChatContent.Image) images.add(block.image)
    }
    return images
}

private fun toolStatus(result: ChatMessage?): ChatToolStatus = when {
    result == null -> ChatToolStatus.Running
    result.isError -> ChatToolStatus.Failed
    else -> ChatToolStatus.Complete
}

private fun buildChatTool(id: String, call: ChatContent.ToolCall?, result: ChatMessage?): ChatTool = ChatTool(
    id = id,
    name = toolName(call, result),
    arguments = callArguments(call),
    output = resultOutput(result),
    images = toolImages(result),
    status = toolStatus(result),
    details = callDetails(call),
    screenshotSize = resultScreenshotSize(result),
)

private fun appendToolItem(items: MutableList<ChatItem>, key: String, entry: ChatTool) {
    val last = items.lastOrNull()
    if (last != null && last.row is ChatRow.Tools) {
        items[items.lastIndex] = last.copy(row = last.row.copy(tools = last.row.tools + entry))
    } else {
        items.add(ChatItem(key, ChatRow.Tools(listOf(entry))))
    }
}

private class ChatItemAccumulator(
    private val calls: Map<String, ChatContent.ToolCall>,
    private val results: Map<String?, ChatMessage>,
) {
    val items = mutableListOf<ChatItem>()
    private val shown = mutableSetOf<String>()

    fun addMessage(messageIndex: Int, message: ChatMessage) {
        val messageKey = messageKeyOf(message, messageIndex)
        if (message.role == ChatRole.Tool) {
            addStandaloneTool(message, messageKey)
            return
        }
        addContentBlocks(message, messageKey)
    }

    private fun addStandaloneTool(message: ChatMessage, messageKey: String) {
        if (message.toolCallId !in calls) {
            addTool(null, results[message.toolCallId] ?: message, "$messageKey:tool:0")
        }
    }

    private fun addContentBlocks(message: ChatMessage, messageKey: String) {
        val text = mutableListOf<String>()
        var textIndex = 0
        for (blockIndex in message.content.indices) {
            textIndex = addContentBlock(message, messageKey, blockIndex, message.content[blockIndex], text, textIndex)
        }
        flushText(message.role, messageKey, textIndex, text)
    }

    private fun addContentBlock(
        message: ChatMessage,
        messageKey: String,
        blockIndex: Int,
        block: ChatContent,
        text: MutableList<String>,
        textIndex: Int,
    ): Int = when (block) {
        is ChatContent.Text -> appendTextBlock(block, blockIndex, text, textIndex)
        is ChatContent.Image -> {
            flushText(message.role, messageKey, textIndex, text)
            items.add(ChatItem("$messageKey:image:$blockIndex", ChatRow.Image(message.role, block.image)))
            textIndex
        }
        is ChatContent.ToolCall -> {
            flushText(message.role, messageKey, textIndex, text)
            addTool(calls[block.id], results[block.id], "$messageKey:tool:$blockIndex")
            textIndex
        }
    }

    private fun appendTextBlock(
        block: ChatContent.Text,
        blockIndex: Int,
        text: MutableList<String>,
        textIndex: Int,
    ): Int {
        val nextIndex = if (text.isEmpty()) blockIndex else textIndex
        text.add(block.text)
        return nextIndex
    }

    private fun flushText(role: ChatRole, messageKey: String, textIndex: Int, text: MutableList<String>) {
        if (text.isEmpty()) return
        val body = text.joinToString("\n")
        if (role != ChatRole.Assistant || body.isNotBlank()) {
            items.add(ChatItem("$messageKey:text:$textIndex", ChatRow.Message(role, body)))
        }
        text.clear()
    }

    private fun addTool(call: ChatContent.ToolCall?, result: ChatMessage?, key: String) {
        val id = toolId(call, result, key)
        if (!shown.add(id)) return
        appendToolItem(items, key, buildChatTool(id, call, result))
    }
}
