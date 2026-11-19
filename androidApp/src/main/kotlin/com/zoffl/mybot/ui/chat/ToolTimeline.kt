package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatTool
import com.zoffl.mybot.stateful.chat.ChatToolStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull

private enum class ToolStepKind { Command, Phone, Screenshot, Click }

private data class ToolStep(
    val tool: ChatTool,
    val index: Int,
    val label: String,
    val kind: ToolStepKind,
    val image: ChatImage? = null,
    val normalizedClickPosition: Pair<Float, Float>? = null,
    val groupingKey: String = tool.name,
)

private data class ToolImage(val image: ChatImage, val normalizedClickPosition: Pair<Float, Float>? = null)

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

@Composable
fun ToolTimeline(tools: List<ChatTool>, precedingScreenshotTool: ChatTool?) {
    val steps = remember(tools, precedingScreenshotTool) { toolSteps(tools, precedingScreenshotTool) }
    val groups = remember(steps) {
        buildList<MutableList<ToolStep>> {
            for (step in steps) {
                val group = lastOrNull()
                if (group?.lastOrNull()?.groupingKey == step.groupingKey) group.add(step)
                else add(mutableListOf(step))
            }
        }
    }
    var expandedSteps by rememberSaveable { mutableStateOf(listOf<String>()) }
    var expandedGroups by rememberSaveable { mutableStateOf(listOf<String>()) }
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val groupedTimeline = groups.any { it.size > 1 }
    var selectedImage by remember { mutableStateOf<ToolImage?>(null) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, lineColor.copy(alpha = 0.65f)),
    ) {
        Column(if (groupedTimeline) Modifier else Modifier.padding(vertical = 4.dp)) {
            groups.forEachIndexed { index, group ->
                val first = group.first()
                val groupKey = "${first.tool.id}:${first.index}"
                val grouped = group.size > 1
                val expanded = groupKey in expandedGroups
                if (groupedTimeline && index > 0) HorizontalDivider(color = lineColor.copy(alpha = 0.65f))
                Column(Modifier.fillMaxWidth().drawBehind {
                    if (!groupedTimeline && index < groups.lastIndex) {
                        val x = 22.dp.toPx()
                        drawLine(lineColor, Offset(x, 30.dp.toPx()), Offset(x, size.height + 16.dp.toPx()), 1.dp.toPx())
                    }
                }) {
                    if (grouped) {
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
                        val statusText = when (status) {
                            ChatToolStatus.Failed -> "${group.count { it.tool.status == status }} failed"
                            ChatToolStatus.Running -> "${group.count { it.tool.status == status }} running"
                            ChatToolStatus.Complete -> "Done"
                        }
                        ToolStepHeader(first, label, status, expanded, group.size, statusText = statusText, groupedBlock = true) {
                            expandedGroups = if (expanded) expandedGroups - groupKey else expandedGroups + groupKey
                        }
                    }
                    if (!grouped || expanded) {
                        Column(if (grouped) Modifier.padding(bottom = 9.dp).drawBehind {
                            val x = 34.dp.toPx()
                            drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                        } else Modifier) {
                            group.forEach { step ->
                                val stepKey = "${step.tool.id}:${step.index}"
                                val stepExpanded = stepKey in expandedSteps
                                ToolStepRow(step, stepExpanded, {
                                    expandedSteps = if (stepExpanded) expandedSteps - stepKey else expandedSteps + stepKey
                                    if (!grouped) {
                                        expandedGroups = if (stepExpanded) expandedGroups - groupKey else (expandedGroups + groupKey).distinct()
                                    }
                                }, { selectedImage = it }, grouped, groupedTimeline)
                            }
                        }
                    }
                }
            }
        }
    }
    selectedImage?.let { selection ->
        Dialog(onDismissRequest = { selectedImage = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(12.dp)) {
                    TextButton(onClick = { selectedImage = null }) { Text("Close preview") }
                    ToolScreenshot(selection.image, selection.normalizedClickPosition, Modifier.fillMaxWidth().heightIn(max = 600.dp))
                }
            }
        }
    }
}

@Composable
private fun ToolStepHeader(
    step: ToolStep,
    label: String,
    status: ChatToolStatus,
    expanded: Boolean,
    count: Int = 1,
    groupedCall: Boolean = false,
    statusText: String? = null,
    groupedBlock: Boolean = false,
    onToggleExpansion: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onToggleExpansion() }.heightIn(min = if (groupedCall) 40.dp else if (groupedBlock) 53.dp else 48.dp)
            .padding(start = if (groupedCall) 45.dp else 12.dp, end = if (groupedCall) 22.dp else 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!groupedCall) {
            if (step.kind == ToolStepKind.Screenshot && step.image != null) {
                ChatImagePreview(step.image, Modifier.size(width = 30.dp, height = 42.dp).clip(RoundedCornerShape(5.dp)), backgroundColor = MaterialTheme.colorScheme.surface)
            } else {
                Surface(color = MaterialTheme.colorScheme.surface) { ToolStepIcon(step.kind) }
            }
        }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, Modifier.weight(1f, fill = false), fontSize = if (groupedCall) 11.sp else 12.sp, lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (count > 1) {
                Surface(shape = RoundedCornerShape(7.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(count.toString(), Modifier.padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 10.sp, lineHeight = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (status != ChatToolStatus.Failed || expanded) {
            Text(statusText ?: when (status) {
                ChatToolStatus.Running -> "Running"
                ChatToolStatus.Complete -> if (step.kind == ToolStepKind.Screenshot && step.image != null) "Image" else "Done"
                ChatToolStatus.Failed -> "Failed"
            }, fontSize = if (groupedCall) 9.sp else 10.sp, color = if (status == ChatToolStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val chevronColor = MaterialTheme.colorScheme.onSurfaceVariant
        Canvas(Modifier.size(12.dp)) {
            val path = Path().apply {
                if (expanded) {
                    moveTo(size.width * 0.2f, size.height * 0.35f)
                    lineTo(size.width * 0.5f, size.height * 0.65f)
                    lineTo(size.width * 0.8f, size.height * 0.35f)
                } else {
                    moveTo(size.width * 0.35f, size.height * 0.2f)
                    lineTo(size.width * 0.65f, size.height * 0.5f)
                    lineTo(size.width * 0.35f, size.height * 0.8f)
                }
            }
            drawPath(path, chevronColor, style = Stroke(1.dp.toPx()))
        }
    }
}

@Composable
private fun ToolStepRow(step: ToolStep, expanded: Boolean, onToggleExpansion: () -> Unit, onSelectImage: (ToolImage) -> Unit, groupedCall: Boolean = false, groupedBlock: Boolean = false) {
    Column(Modifier.fillMaxWidth()) {
        ToolStepHeader(step, if (groupedCall) step.callLabel() else step.label, step.tool.status, expanded,
            groupedCall = groupedCall, groupedBlock = groupedBlock, onToggleExpansion = onToggleExpansion)
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(start = if (groupedCall) 75.dp else 42.dp, end = if (groupedCall) 22.dp else 12.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                step.image?.let { image ->
                    TextButton(onClick = { onSelectImage(ToolImage(image, step.normalizedClickPosition)) }) {
                        Text(if (step.kind == ToolStepKind.Click) "View click" else "Open screenshot")
                    }
                    if (step.kind == ToolStepKind.Screenshot) {
                        Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable { onSelectImage(ToolImage(image)) }) {
                            ChatImagePreview(image, Modifier.size(width = 96.dp, height = 144.dp), backgroundColor = MaterialTheme.colorScheme.surface)
                        }
                    }
                }
                if (step.tool.arguments.isNotBlank()) ToolDetail("Arguments", step.tool.arguments)
                step.tool.output?.takeIf { it.isNotBlank() }?.let { ToolDetail("Output", it) }
                if (step.kind != ToolStepKind.Screenshot && step.kind != ToolStepKind.Click) {
                    step.tool.images.forEach { image ->
                        Box(Modifier.clickable { onSelectImage(ToolImage(image)) }) {
                            ChatImagePreview(image, Modifier.size(width = 96.dp, height = 144.dp), backgroundColor = MaterialTheme.colorScheme.surface)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolDetail(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            SelectionContainer {
                Text(value, Modifier.padding(10.dp), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ToolStepIcon(kind: ToolStepKind) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(20.dp)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            val path = Path().apply {
                when (kind) {
                    ToolStepKind.Command -> { moveTo(4f, 6f); lineTo(9f, 12f); lineTo(4f, 18f); moveTo(12f, 18f); lineTo(20f, 18f) }
                    ToolStepKind.Screenshot -> { moveTo(7f, 3f); lineTo(4f, 3f); lineTo(4f, 8f); moveTo(17f, 3f); lineTo(20f, 3f); lineTo(20f, 8f); moveTo(4f, 16f); lineTo(4f, 21f); lineTo(7f, 21f); moveTo(20f, 16f); lineTo(20f, 21f); lineTo(17f, 21f) }
                    ToolStepKind.Click -> { moveTo(7f, 3f); lineTo(7f, 19f); lineTo(11f, 15f); lineTo(15f, 22f); lineTo(18f, 20f); lineTo(14f, 13f); lineTo(20f, 12f); close() }
                    ToolStepKind.Phone -> { moveTo(7f, 3f); lineTo(17f, 3f); lineTo(17f, 21f); lineTo(7f, 21f); close(); moveTo(11f, 18f); lineTo(13f, 18f) }
                }
            }
            drawPath(path, color, style = Stroke(1.6f))
        }
    }
}

