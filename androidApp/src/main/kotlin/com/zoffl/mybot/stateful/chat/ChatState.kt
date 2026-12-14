package com.zoffl.mybot.stateful.chat
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.settings.ModelRef
import kotlinx.serialization.Serializable

enum class ChatPhase { NotStarted, Starting, Ready, Responding, Finishing, Failed }

enum class ChatControl { Stop, Clear }

enum class ThinkingLevel { Off, Minimal, Low, Medium, High, Xhigh, Max }

enum class CompactionReason { Manual, Threshold, Overflow }

sealed interface PiActivity {
    data object Idle : PiActivity
    data object Working : PiActivity
    data class Waiting(val pollAt: Long) : PiActivity
    data class RunningTool(val name: String) : PiActivity
    data class Compacting(val reason: CompactionReason) : PiActivity
    data class Retrying(
        val attempt: Int,
        val maxAttempts: Int?,
        val delayMs: Long,
        val reason: CompactionReason? = null,
    ) : PiActivity
}

enum class ChatRole { User, Assistant, Tool }

data class ChatPrompt(val text: String, val images: List<ChatImage>)

sealed interface ChatToolCallDetails {
    data class Command(val target: String) : ChatToolCallDetails
    data object PhoneApps : ChatToolCallDetails
    data class Phone(val actions: List<PhoneToolAction>, val includesScreenshot: Boolean) : ChatToolCallDetails
}

data class PhoneTapLocation(val x: Float, val y: Float, val xLabel: String, val yLabel: String)

sealed interface PhoneToolAction {
    data class Tap(val location: PhoneTapLocation? = null) : PhoneToolAction
    data object LongPress : PhoneToolAction
    data object Swipe : PhoneToolAction
    data object Type : PhoneToolAction
    data object EditorAction : PhoneToolAction
    data class Press(val key: String) : PhoneToolAction
    data object OpenApp : PhoneToolAction
    data object Wait : PhoneToolAction
    data class Other(val command: String?) : PhoneToolAction
}

data class ScreenshotSize(val width: Float, val height: Float)

sealed interface ChatContent {
    data class Image(val image: ChatImage) : ChatContent
    data class Text(val text: String) : ChatContent
    data class ToolCall(
        val id: String,
        val name: String = "",
        val arguments: String = "",
        val details: ChatToolCallDetails? = null,
    ) : ChatContent
}

data class ChatMessage(
    val role: ChatRole,
    val content: List<ChatContent>,
    val toolCallId: String? = null,
    val id: String? = null,
    val toolName: String? = null,
    val isError: Boolean = false,
    val screenshotSize: ScreenshotSize? = null,
)

val ChatMessage.text: String
    get() = content.filterIsInstance<ChatContent.Text>().joinToString("\n") { it.text }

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

@Serializable
data class CompletedAssistantMessage(val durableId: String, val messageId: String)

data class ChatState(
    val model: ModelRef? = null,
    val phase: ChatPhase = ChatPhase.Starting,
    val agentBusy: Boolean = false,
    val pendingControl: ChatControl? = null,
    val messages: List<ChatMessage> = emptyList(),
    val error: String? = null,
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
    val rejectedPrompt: ChatPrompt? = null,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
    val modelName: String? = null,
)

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
            output = result?.text,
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
