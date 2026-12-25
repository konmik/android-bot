package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.settings.ModelRef

enum class ThinkingLevel { Off, Minimal, Low, Medium, High, Xhigh, Max }

enum class CompactionReason { Manual, Threshold, Overflow }

sealed interface PiActivity {
    data object Idle : PiActivity
    data object Working : PiActivity
    data class Waiting(val pollAt: Long) : PiActivity
    data class RunningTool(val name: String) : PiActivity
    data class Compacting(val reason: CompactionReason) : PiActivity
    data class Retrying(val attempt: Int, val maxAttempts: Int?, val delayMs: Long, val reason: CompactionReason? = null) : PiActivity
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
    data class ToolCall(val id: String, val name: String = "", val arguments: String = "", val details: ChatToolCallDetails? = null) : ChatContent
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

fun chatMessageText(message: ChatMessage): String =
    message.content.filterIsInstance<ChatContent.Text>().joinToString("\n") { it.text }

data class CompletedAssistantMessage(val durableId: String, val messageId: String)

data class SessionSnapshot(
    val model: ModelRef? = null,
    val modelName: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val isStreaming: Boolean = false,
    val isBusy: Boolean = false,
    val activity: PiActivity = PiActivity.Idle,
    val activityMessage: String = "",
    val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
)

sealed interface PiSessionEvent {
    data class Snapshot(val snapshot: SessionSnapshot, val error: String? = null) : PiSessionEvent
    data class PromptReply(val accepted: Boolean, val error: String? = null) : PiSessionEvent
    data class SteerReply(val accepted: Boolean, val error: String? = null) : PiSessionEvent
    data class HistoryReply(val accepted: Boolean, val error: String? = null) : PiSessionEvent
    data class StopReply(val accepted: Boolean, val error: String? = null) : PiSessionEvent
    data class ClearReply(val accepted: Boolean, val error: String? = null) : PiSessionEvent
    data class Fatal(val error: String) : PiSessionEvent
}
