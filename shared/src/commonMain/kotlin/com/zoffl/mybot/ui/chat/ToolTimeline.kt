package com.zoffl.mybot.ui.chat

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
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatTool
import com.zoffl.mybot.chat.ChatToolStatus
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
    val click: Pair<Float, Float>? = null,
)

private data class ToolImage(val image: ChatImage, val click: Pair<Float, Float>? = null)

private fun objectValue(value: String?): JsonObject? = value?.let {
    runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
}

private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.content

private fun toolSteps(tools: List<ChatTool>, precedingScreenshot: ChatTool?): List<ToolStep> = buildList {
    var preceding = precedingScreenshot
    for (tool in tools) {
        val arguments = objectValue(tool.arguments)
        if (tool.name == "phone" && (arguments != null || tool.images.isNotEmpty())) {
            val actions = (arguments?.get("actions") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            for ((index, action) in actions.withIndex()) {
                val command = action.text("command")
                val x = (action["x"] as? JsonPrimitive)?.floatOrNull
                val y = (action["y"] as? JsonPrimitive)?.floatOrNull
                val source = preceding
                val screenshot = (objectValue(source?.output)?.get("results") as? JsonArray)
                    ?.filterIsInstance<JsonObject>()?.lastOrNull { it.text("command") == "screenshot" }
                    ?.get("result") as? JsonObject
                val width = (screenshot?.get("width") as? JsonPrimitive)?.floatOrNull
                val height = (screenshot?.get("height") as? JsonPrimitive)?.floatOrNull
                val click = if (x != null && y != null && width != null && height != null && width > 0 && height > 0) {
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
                    if (command == "tap") source?.images?.firstOrNull() else null, click))
            }
            if ((arguments?.get("screenshot") as? JsonPrimitive)?.booleanOrNull != false || tool.images.isNotEmpty()) {
                add(ToolStep(tool, actions.size, "Screenshot", ToolStepKind.Screenshot, tool.images.firstOrNull()))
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
        if (tool.name == "phone" && tool.images.isNotEmpty()) preceding = tool
    }
}

@Composable
internal fun ToolTimeline(tools: List<ChatTool>, precedingScreenshot: ChatTool?) {
    val steps = remember(tools, precedingScreenshot) { toolSteps(tools, precedingScreenshot) }
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    var selectedImage by remember { mutableStateOf<ToolImage?>(null) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, lineColor.copy(alpha = 0.65f)),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            steps.forEachIndexed { index, step ->
                var expanded by rememberSaveable(step.tool.id, step.index) { mutableStateOf(false) }
                Column(Modifier.fillMaxWidth().drawBehind {
                    if (index < steps.lastIndex) {
                        val x = 10.dp.toPx()
                        drawLine(lineColor, Offset(x, 30.dp.toPx()), Offset(x, size.height + 16.dp.toPx()), 1.dp.toPx())
                    }
                }) {
                    Row(
                        Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 48.dp).padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (step.kind == ToolStepKind.Screenshot && step.image != null) {
                            ChatImagePreview(step.image, Modifier.size(width = 30.dp, height = 42.dp).clip(RoundedCornerShape(5.dp)))
                        } else {
                            Surface(color = MaterialTheme.colorScheme.surface) { ToolStepIcon(step.kind) }
                        }
                        Text(step.label, Modifier.weight(1f), fontSize = 12.sp, lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(when (step.tool.status) {
                            ChatToolStatus.Running -> "Running"
                            ChatToolStatus.Complete -> if (step.kind == ToolStepKind.Screenshot && step.image != null) "Image" else "Done"
                            ChatToolStatus.Failed -> "Failed"
                        }, fontSize = 10.sp, color = if (step.tool.status == ChatToolStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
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
                    if (expanded) {
                        Column(Modifier.fillMaxWidth().padding(start = 30.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            step.image?.let { image ->
                                TextButton(onClick = { selectedImage = ToolImage(image, step.click) }) {
                                    Text(if (step.kind == ToolStepKind.Click) "View click" else "Open screenshot")
                                }
                                if (step.kind == ToolStepKind.Screenshot) {
                                    Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable { selectedImage = ToolImage(image) }) {
                                        ChatImagePreview(image, Modifier.size(width = 96.dp, height = 144.dp))
                                    }
                                }
                            }
                            if (step.tool.arguments.isNotBlank()) ToolDetail("Arguments", step.tool.arguments)
                            step.tool.output?.takeIf { it.isNotBlank() }?.let { ToolDetail("Output", it) }
                            if (step.kind != ToolStepKind.Screenshot && step.kind != ToolStepKind.Click) {
                                step.tool.images.forEach { image ->
                                    Box(Modifier.clickable { selectedImage = ToolImage(image) }) {
                                        ChatImagePreview(image, Modifier.size(width = 96.dp, height = 144.dp))
                                    }
                                }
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
                    ToolScreenshot(selection.image, selection.click, Modifier.fillMaxWidth().heightIn(max = 600.dp))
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

@Composable
internal expect fun ToolScreenshot(image: ChatImage, click: Pair<Float, Float>?, modifier: Modifier)
