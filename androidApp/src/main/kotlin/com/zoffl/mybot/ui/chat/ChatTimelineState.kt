package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatRow
import com.zoffl.mybot.stateful.chat.ChatTool
import com.zoffl.mybot.stateful.chat.ChatToolStatus
import com.zoffl.mybot.stateful.chat.toChatItems
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull

data class ChatTimelineState(
    val turns: List<ChatTurn> = emptyList(),
    val hasMessages: Boolean = false,
)

data class ChatTimelineItem(val key: String, val row: ChatTimelineRow)

sealed interface ChatTimelineRow {
    data class Message(val role: ChatRole, val text: String) : ChatTimelineRow
    data class Image(val role: ChatRole, val image: ChatImage) : ChatTimelineRow
    data class Tools(val timeline: ToolTimelineState) : ChatTimelineRow
}

enum class ToolStepKind { Command, Phone, Screenshot, Click }

data class ToolTimelineState(val groups: List<ToolStepGroupState>)

data class ToolStepGroupState(
    val key: String,
    val header: ToolStepHeaderState?,
    val steps: List<ToolStepState>,
)

data class ToolStepHeaderState(
    val label: String,
    val kind: ToolStepKind,
    val status: ChatToolStatus,
    val thumbnail: ChatImage?,
)

data class ToolStepState(
    val key: String,
    val header: ToolStepHeaderState,
    val arguments: String?,
    val output: String?,
    val preview: ToolImage?,
    val attachments: List<ChatImage>,
)

data class ToolImage(val image: ChatImage, val normalizedClickPosition: Pair<Float, Float>? = null)

fun chatTimeline(messages: List<ChatMessage>): ChatTimelineState {
    val userMessageKeys = messages.mapIndexedNotNull { index, message ->
        if (message.role == ChatRole.User) message.id?.let { "message:$it" } ?: "local:$index" else null
    }.toSet()
    var precedingScreenshotTool: ChatTool? = null
    val items = messages.toChatItems().map { item ->
        val row = when (val source = item.row) {
            is ChatRow.Message -> ChatTimelineRow.Message(source.role, source.text)
            is ChatRow.Image -> ChatTimelineRow.Image(source.role, source.image)
            is ChatRow.Tools -> {
                val timeline = toolTimeline(source.tools, precedingScreenshotTool)
                precedingScreenshotTool = source.tools.lastOrNull { it.name == "phone" && it.images.isNotEmpty() }
                    ?: precedingScreenshotTool
                ChatTimelineRow.Tools(timeline)
            }
        }
        ChatTimelineItem(item.key, row)
    }
    return ChatTimelineState(chatTurns(items, userMessageKeys), hasMessages = messages.isNotEmpty())
}

private data class ToolStep(
    val tool: ChatTool,
    val index: Int,
    val label: String,
    val kind: ToolStepKind,
    val image: ChatImage? = null,
    val normalizedClickPosition: Pair<Float, Float>? = null,
    val groupingKey: String = tool.name,
)

private fun ToolStep.callLabel(): String {
    val arguments = parseJsonObject(tool.arguments)
    return when (tool.name) {
        "read", "write", "edit" -> arguments?.text("path")?.substringAfterLast('/')?.substringAfterLast('\\')
        "bash" -> arguments?.text("command")
        "find", "grep" -> arguments?.text("pattern")
        "ls" -> arguments?.text("path")
        else -> null
    }?.takeIf { it.isNotBlank() } ?: label
}

private fun parseJsonObject(value: String?): JsonObject? = value?.let {
    when (val parsed = captureResult("Invalid tool details.") { Json.parseToJsonElement(it) as? JsonObject }) {
        is Result.Success -> parsed.value
        is Result.Failure -> null
    }
}

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.content

private fun toolSteps(tools: List<ChatTool>, precedingScreenshotTool: ChatTool?): List<ToolStep> = buildList {
    var previousScreenshotTool = precedingScreenshotTool
    for (tool in tools) {
        val arguments = parseJsonObject(tool.arguments)
        if (tool.name == "phone" && arguments?.containsKey("apps") == true) {
            add(ToolStep(tool, 0, "Find apps", ToolStepKind.Command, groupingKey = "phone:apps"))
        } else if (tool.name == "phone" && (arguments != null || tool.images.isNotEmpty())) {
            val actions = (arguments?.get("actions") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            for ((index, action) in actions.withIndex()) {
                val command = action.text("command")
                val x = (action["x"] as? JsonPrimitive)?.floatOrNull
                val y = (action["y"] as? JsonPrimitive)?.floatOrNull
                val screenshotTool = previousScreenshotTool
                val screenshot = (parseJsonObject(screenshotTool?.output)?.get("results") as? JsonArray)
                    ?.filterIsInstance<JsonObject>()?.lastOrNull { it.text("command") == "screenshot" }
                    ?.get("result") as? JsonObject
                val width = (screenshot?.get("width") as? JsonPrimitive)?.floatOrNull
                val height = (screenshot?.get("height") as? JsonPrimitive)?.floatOrNull
                val normalizedClickPosition = if (x != null && y != null && width != null && height != null && width > 0 && height > 0) {
                    (x / width) to (y / height)
                } else null
                val label = when (command) {
                    "tap" -> if (x != null && y != null) "Click at ${action.text("x")}, ${action.text("y")}" else "Click"
                    "long-press" -> "Long press"
                    "swipe" -> "Swipe"
                    "type" -> "Type text"
                    "editor-action" -> "Keyboard action"
                    "press" -> "Press ${action.text("action").orEmpty()}"
                    "intent" -> "Open app"
                    "wait" -> "Wait"
                    else -> "Phone action"
                }
                add(ToolStep(tool, index, label, if (command == "tap") ToolStepKind.Click else ToolStepKind.Phone,
                    if (command == "tap") screenshotTool?.images?.firstOrNull() else null, normalizedClickPosition, "phone:$command"))
            }
            if ((arguments?.get("screenshot") as? JsonPrimitive)?.booleanOrNull != false || tool.images.isNotEmpty()) {
                add(ToolStep(tool, actions.size, "Screenshot", ToolStepKind.Screenshot, tool.images.firstOrNull(), groupingKey = "phone:screenshot"))
            }
            if (actions.isEmpty() && (arguments?.get("screenshot") as? JsonPrimitive)?.booleanOrNull == false && tool.images.isEmpty()) {
                add(ToolStep(tool, 0, "Phone", ToolStepKind.Phone))
            }
        } else {
            val label = when (tool.name) {
                "bash" -> "Run command"
                "read" -> "Read file"
                "write" -> "Write file"
                "edit" -> "Edit file"
                "find" -> "Find files"
                "grep" -> "Search files"
                "ls" -> "List files"
                else -> tool.name.ifBlank { "Tool" }
            }
            add(ToolStep(tool, 0, label, ToolStepKind.Command))
        }
        if (tool.name == "phone" && tool.images.isNotEmpty()) previousScreenshotTool = tool
    }
}

fun toolTimeline(tools: List<ChatTool>, precedingScreenshotTool: ChatTool?): ToolTimelineState {
    val groups = buildList<MutableList<ToolStep>> {
        for (step in toolSteps(tools, precedingScreenshotTool)) {
            val group = lastOrNull()
            if (group?.lastOrNull()?.groupingKey == step.groupingKey) group.add(step)
            else add(mutableListOf(step))
        }
    }
    return ToolTimelineState(groups.map { group ->
        val first = group.first()
        val groupHeader = if (group.size > 1) groupHeader(group) else null
        ToolStepGroupState(
            key = first.key,
            header = groupHeader,
            steps = group.map { it.screenState(inGroup = groupHeader != null) },
        )
    })
}

private val ToolStep.key: String get() = "${tool.id}:$index"

private fun groupHeader(group: List<ToolStep>): ToolStepHeaderState {
    val first = group.first()
    val status = when {
        group.any { it.tool.status == ChatToolStatus.Running } -> ChatToolStatus.Running
        group.any { it.tool.status == ChatToolStatus.Failed } -> ChatToolStatus.Failed
        else -> ChatToolStatus.Complete
    }
    val label = when (first.kind) {
        ToolStepKind.Screenshot -> "Screenshots"
        ToolStepKind.Click -> "Clicks"
        ToolStepKind.Phone -> "Phone actions"
        ToolStepKind.Command -> when (first.tool.name) {
            "bash" -> "Run commands"
            "read" -> "Read files"
            "write" -> "Write files"
            "edit" -> "Edit files"
            else -> first.label
        }
    }
    return ToolStepHeaderState(label, first.kind, status, first.image.takeIf { first.kind == ToolStepKind.Screenshot })
}

private fun ToolStep.screenState(inGroup: Boolean): ToolStepState {
    val thumbnail = image.takeIf { kind == ToolStepKind.Screenshot }
    return ToolStepState(
        key = key,
        header = ToolStepHeaderState(
            label = if (inGroup) callLabel() else label,
            kind = kind,
            status = tool.status,
            thumbnail = thumbnail,
        ),
        arguments = tool.arguments.takeIf { it.isNotBlank() },
        output = tool.output?.takeIf { it.isNotBlank() },
        preview = image?.let { ToolImage(it, normalizedClickPosition) },
        attachments = if (kind == ToolStepKind.Screenshot || kind == ToolStepKind.Click) emptyList() else tool.images,
    )
}
