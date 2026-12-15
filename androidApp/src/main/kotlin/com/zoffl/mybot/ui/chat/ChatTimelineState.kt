package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.runtime.ChatMessage
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.gateway.runtime.ChatToolCallDetails
import com.zoffl.mybot.gateway.runtime.PhoneToolAction
import com.zoffl.mybot.stateful.chat.ChatRow
import com.zoffl.mybot.stateful.chat.ChatTool
import com.zoffl.mybot.stateful.chat.ChatToolStatus
import com.zoffl.mybot.stateful.chat.toChatItems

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

private fun ToolStep.callLabel(): String =
    (tool.details as? ChatToolCallDetails.Command)?.target ?: label

private fun toolSteps(tools: List<ChatTool>, precedingScreenshotTool: ChatTool?): List<ToolStep> = buildList {
    var previousScreenshotTool = precedingScreenshotTool
    for (tool in tools) {
        when (val details = tool.details) {
            ChatToolCallDetails.PhoneApps -> add(ToolStep(tool, 0, "Find apps", ToolStepKind.Command, groupingKey = "phone:apps"))
            is ChatToolCallDetails.Phone -> {
                for ((index, action) in details.actions.withIndex()) {
                    add(phoneActionStep(tool, index, action, previousScreenshotTool))
                }
                if (details.includesScreenshot || tool.images.isNotEmpty()) {
                    add(ToolStep(tool, details.actions.size, "Screenshot", ToolStepKind.Screenshot, tool.images.firstOrNull(), groupingKey = "phone:screenshot"))
                }
                if (details.actions.isEmpty() && !details.includesScreenshot && tool.images.isEmpty()) {
                    add(ToolStep(tool, 0, "Phone", ToolStepKind.Phone))
                }
            }
            else -> if (tool.name == "phone" && tool.images.isNotEmpty()) {
                add(ToolStep(tool, 0, "Screenshot", ToolStepKind.Screenshot, tool.images.firstOrNull(), groupingKey = "phone:screenshot"))
            } else {
                add(ToolStep(tool, 0, commandLabel(tool.name), ToolStepKind.Command))
            }
        }
        if (tool.name == "phone" && tool.images.isNotEmpty()) previousScreenshotTool = tool
    }
}

private fun phoneActionStep(
    tool: ChatTool,
    index: Int,
    action: PhoneToolAction,
    screenshotTool: ChatTool?,
): ToolStep {
    val (label, groupingKey) = when (action) {
        is PhoneToolAction.Tap -> (action.location?.let { "Click at ${it.xLabel}, ${it.yLabel}" } ?: "Click") to "phone:tap"
        PhoneToolAction.LongPress -> "Long press" to "phone:long-press"
        PhoneToolAction.Swipe -> "Swipe" to "phone:swipe"
        PhoneToolAction.Type -> "Type text" to "phone:type"
        PhoneToolAction.EditorAction -> "Keyboard action" to "phone:editor-action"
        is PhoneToolAction.Press -> "Press ${action.key}" to "phone:press"
        PhoneToolAction.OpenApp -> "Open app" to "phone:intent"
        PhoneToolAction.Wait -> "Wait" to "phone:wait"
        is PhoneToolAction.Other -> "Phone action" to "phone:${action.command}"
    }
    val tapLocation = (action as? PhoneToolAction.Tap)?.location
    val screenshotSize = screenshotTool?.screenshotSize
    val normalizedClickPosition = if (tapLocation != null && screenshotSize != null) {
        (tapLocation.x / screenshotSize.width) to (tapLocation.y / screenshotSize.height)
    } else null
    return ToolStep(
        tool = tool,
        index = index,
        label = label,
        kind = if (action is PhoneToolAction.Tap) ToolStepKind.Click else ToolStepKind.Phone,
        image = if (action is PhoneToolAction.Tap) screenshotTool?.images?.firstOrNull() else null,
        normalizedClickPosition = normalizedClickPosition,
        groupingKey = groupingKey,
    )
}

private fun commandLabel(name: String): String = when (name) {
    "bash" -> "Run command"
    "read" -> "Read file"
    "write" -> "Write file"
    "edit" -> "Edit file"
    "find" -> "Find files"
    "grep" -> "Search files"
    "ls" -> "List files"
    else -> name.ifBlank { "Tool" }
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
            key = toolStepKey(first),
            header = groupHeader,
            steps = group.map { it.screenState(inGroup = groupHeader != null) },
        )
    })
}

private fun toolStepKey(step: ToolStep): String = "${step.tool.id}:${step.index}"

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
        key = toolStepKey(this),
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
