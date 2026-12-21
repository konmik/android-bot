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

private val CommandLabels = mapOf(
    "bash" to "Run command",
    "read" to "Read file",
    "write" to "Write file",
    "edit" to "Edit file",
    "find" to "Find files",
    "grep" to "Search files",
    "ls" to "List files",
)

private val GroupCommandLabels = mapOf(
    "bash" to "Run commands",
    "read" to "Read files",
    "write" to "Write files",
    "edit" to "Edit files",
)

private val GroupKindLabels = mapOf(
    ToolStepKind.Screenshot to "Screenshots",
    ToolStepKind.Click to "Clicks",
    ToolStepKind.Phone to "Phone actions",
)

private val SimplePhoneActionLabels = mapOf<PhoneToolAction, Pair<String, String>>(
    PhoneToolAction.LongPress to ("Long press" to "phone:long-press"),
    PhoneToolAction.Swipe to ("Swipe" to "phone:swipe"),
    PhoneToolAction.Type to ("Type text" to "phone:type"),
    PhoneToolAction.EditorAction to ("Keyboard action" to "phone:editor-action"),
    PhoneToolAction.OpenApp to ("Open app" to "phone:intent"),
    PhoneToolAction.Wait to ("Wait" to "phone:wait"),
)

private fun userMessageKey(index: Int, message: ChatMessage): String? {
    if (message.role != ChatRole.User) return null
    val id = message.id
    return if (id != null) "message:$id" else "local:$index"
}

private fun userMessageKeys(messages: List<ChatMessage>): Set<String> =
    messages.mapIndexedNotNull(::userMessageKey).toSet()

private fun isPhoneScreenshotTool(tool: ChatTool): Boolean =
    tool.name == "phone" && tool.images.isNotEmpty()

private fun lastScreenshotTool(tools: List<ChatTool>): ChatTool? =
    tools.lastOrNull(::isPhoneScreenshotTool)

private fun timelineRowOf(source: ChatRow, precedingScreenshotTool: ChatTool?): ChatTimelineRow = when (source) {
    is ChatRow.Message -> ChatTimelineRow.Message(source.role, source.text)
    is ChatRow.Image -> ChatTimelineRow.Image(source.role, source.image)
    is ChatRow.Tools -> ChatTimelineRow.Tools(toolTimeline(source.tools, precedingScreenshotTool))
}

private fun nextScreenshotTool(row: ChatRow, current: ChatTool?): ChatTool? {
    if (row !is ChatRow.Tools) return current
    return lastScreenshotTool(row.tools) ?: current
}

fun chatTimeline(messages: List<ChatMessage>): ChatTimelineState {
    val keys = userMessageKeys(messages)
    var precedingScreenshotTool: ChatTool? = null
    val items = messages.toChatItems().map { item ->
        val row = timelineRowOf(item.row, precedingScreenshotTool)
        precedingScreenshotTool = nextScreenshotTool(item.row, precedingScreenshotTool)
        ChatTimelineItem(item.key, row)
    }
    return ChatTimelineState(chatTurns(items, keys), hasMessages = messages.isNotEmpty())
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
        addAll(stepsForTool(tool, previousScreenshotTool))
        if (isPhoneScreenshotTool(tool)) previousScreenshotTool = tool
    }
}

private fun stepsForTool(tool: ChatTool, previousScreenshotTool: ChatTool?): List<ToolStep> =
    when (val details = tool.details) {
        ChatToolCallDetails.PhoneApps -> listOf(ToolStep(tool, 0, "Find apps", ToolStepKind.Command, groupingKey = "phone:apps"))
        is ChatToolCallDetails.Phone -> phoneToolSteps(tool, details, previousScreenshotTool)
        else -> listOf(fallbackToolStep(tool))
    }

private fun phoneToolSteps(
    tool: ChatTool,
    details: ChatToolCallDetails.Phone,
    previousScreenshotTool: ChatTool?,
): List<ToolStep> = buildList {
    for ((index, action) in details.actions.withIndex()) {
        add(phoneActionStep(tool, index, action, previousScreenshotTool))
    }
    if (details.includesScreenshot || tool.images.isNotEmpty()) {
        add(ToolStep(tool, details.actions.size, "Screenshot", ToolStepKind.Screenshot, tool.images.firstOrNull(), groupingKey = "phone:screenshot"))
    }
    if (isEmpty()) {
        add(ToolStep(tool, 0, "Phone", ToolStepKind.Phone))
    }
}

private fun fallbackToolStep(tool: ChatTool): ToolStep =
    if (isPhoneScreenshotTool(tool)) {
        ToolStep(tool, 0, "Screenshot", ToolStepKind.Screenshot, tool.images.firstOrNull(), groupingKey = "phone:screenshot")
    } else {
        ToolStep(tool, 0, commandLabel(tool.name), ToolStepKind.Command)
    }

private fun tapLabel(action: PhoneToolAction.Tap): String {
    val location = action.location ?: return "Click"
    return "Click at ${location.xLabel}, ${location.yLabel}"
}

private fun tapClickPosition(action: PhoneToolAction.Tap, screenshotTool: ChatTool?): Pair<Float, Float>? {
    val tapLocation = action.location ?: return null
    val screenshotSize = screenshotTool?.screenshotSize ?: return null
    return (tapLocation.x / screenshotSize.width) to (tapLocation.y / screenshotSize.height)
}

private fun tapActionStep(
    tool: ChatTool,
    index: Int,
    action: PhoneToolAction.Tap,
    screenshotTool: ChatTool?,
): ToolStep = ToolStep(
    tool = tool,
    index = index,
    label = tapLabel(action),
    kind = ToolStepKind.Click,
    image = screenshotTool?.images?.firstOrNull(),
    normalizedClickPosition = tapClickPosition(action, screenshotTool),
    groupingKey = "phone:tap",
)

private fun dynamicPhoneActionLabel(action: PhoneToolAction): Pair<String, String> = when (action) {
    is PhoneToolAction.Press -> "Press ${action.key}" to "phone:press"
    is PhoneToolAction.Other -> "Phone action" to "phone:${action.command}"
    else -> "Phone action" to "phone:action"
}

private fun phoneActionLabel(action: PhoneToolAction): Pair<String, String> =
    SimplePhoneActionLabels[action] ?: dynamicPhoneActionLabel(action)

private fun phoneActionStep(
    tool: ChatTool,
    index: Int,
    action: PhoneToolAction,
    screenshotTool: ChatTool?,
): ToolStep {
    if (action is PhoneToolAction.Tap) return tapActionStep(tool, index, action, screenshotTool)
    val (label, groupingKey) = phoneActionLabel(action)
    return ToolStep(
        tool = tool,
        index = index,
        label = label,
        kind = ToolStepKind.Phone,
        groupingKey = groupingKey,
    )
}

private fun commandLabel(name: String): String =
    CommandLabels[name] ?: name.ifBlank { "Tool" }

private fun groupToolSteps(steps: List<ToolStep>): List<List<ToolStep>> = buildList<MutableList<ToolStep>> {
    for (step in steps) {
        val group = lastOrNull()
        if (group != null && group.last().groupingKey == step.groupingKey) group.add(step)
        else add(mutableListOf(step))
    }
}

private fun toToolStepGroupState(group: List<ToolStep>): ToolStepGroupState {
    val first = group.first()
    val header = if (group.size > 1) groupHeader(group) else null
    val inGroup = header != null
    return ToolStepGroupState(
        key = toolStepKey(first),
        header = header,
        steps = group.map { it.screenState(inGroup = inGroup) },
    )
}

fun toolTimeline(tools: List<ChatTool>, precedingScreenshotTool: ChatTool?): ToolTimelineState {
    val groups = groupToolSteps(toolSteps(tools, precedingScreenshotTool))
    return ToolTimelineState(groups.map(::toToolStepGroupState))
}

private fun toolStepKey(step: ToolStep): String = "${step.tool.id}:${step.index}"

private fun hasStatus(group: List<ToolStep>, status: ChatToolStatus): Boolean =
    group.any { it.tool.status == status }

private fun groupStatus(group: List<ToolStep>): ChatToolStatus = when {
    hasStatus(group, ChatToolStatus.Running) -> ChatToolStatus.Running
    hasStatus(group, ChatToolStatus.Failed) -> ChatToolStatus.Failed
    else -> ChatToolStatus.Complete
}

private fun groupCommandLabel(first: ToolStep): String =
    GroupCommandLabels[first.tool.name] ?: first.label

private fun groupLabel(first: ToolStep): String =
    GroupKindLabels[first.kind] ?: groupCommandLabel(first)

private fun groupHeader(group: List<ToolStep>): ToolStepHeaderState {
    val first = group.first()
    val thumbnail = if (first.kind == ToolStepKind.Screenshot) first.image else null
    return ToolStepHeaderState(groupLabel(first), first.kind, groupStatus(group), thumbnail)
}

private fun String?.nonBlankOrNull(): String? =
    if (this != null && isNotBlank()) this else null

private fun ToolStep.stepAttachments(): List<ChatImage> =
    if (kind == ToolStepKind.Screenshot || kind == ToolStepKind.Click) emptyList() else tool.images

private fun ToolStep.stepPreview(): ToolImage? =
    image?.let { ToolImage(it, normalizedClickPosition) }

private fun ToolStep.screenState(inGroup: Boolean): ToolStepState {
    val thumbnail = if (kind == ToolStepKind.Screenshot) image else null
    val stepLabel = if (inGroup) callLabel() else label
    return ToolStepState(
        key = toolStepKey(this),
        header = ToolStepHeaderState(stepLabel, kind, tool.status, thumbnail),
        arguments = tool.arguments.nonBlankOrNull(),
        output = tool.output.nonBlankOrNull(),
        preview = stepPreview(),
        attachments = stepAttachments(),
    )
}
