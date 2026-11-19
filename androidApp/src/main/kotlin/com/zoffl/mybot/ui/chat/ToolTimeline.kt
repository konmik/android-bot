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
import com.zoffl.mybot.gateway.chat.ChatImagePresentation
import com.zoffl.mybot.gateway.chat.ChatImageRequest
import com.zoffl.mybot.stateful.chat.ChatToolStatus

@Composable
fun ToolTimeline(
    timeline: ToolTimelineState,
    images: Map<ChatImageRequest, ChatImagePresentation>,
    onImageVisible: (ChatImageRequest) -> Unit,
) {
    var expandedSteps by rememberSaveable { mutableStateOf(listOf<String>()) }
    var expandedGroups by rememberSaveable { mutableStateOf(listOf<String>()) }
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val groupedTimeline = timeline.groups.any { it.header != null }
    var selectedImage by remember { mutableStateOf<ToolImage?>(null) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, lineColor.copy(alpha = 0.65f)),
    ) {
        Column(if (groupedTimeline) Modifier else Modifier.padding(vertical = 4.dp)) {
            timeline.groups.forEachIndexed { index, group ->
                val grouped = group.header != null
                val expanded = group.key in expandedGroups
                if (groupedTimeline && index > 0) HorizontalDivider(color = lineColor.copy(alpha = 0.65f))
                Column(Modifier.fillMaxWidth().drawBehind {
                    if (!groupedTimeline && index < timeline.groups.lastIndex) {
                        val x = 22.dp.toPx()
                        drawLine(lineColor, Offset(x, 30.dp.toPx()), Offset(x, size.height + 16.dp.toPx()), 1.dp.toPx())
                    }
                }) {
                    group.header?.let { header ->
                        val statusCount = group.steps.count { it.header.status == header.status }
                        ToolStepHeader(header, expanded, group.steps.size, statusCount = statusCount,
                            groupedBlock = true, images = images, onImageVisible = onImageVisible) {
                            expandedGroups = if (expanded) expandedGroups - group.key else expandedGroups + group.key
                        }
                    }
                    if (!grouped || expanded) {
                        Column(if (grouped) Modifier.padding(bottom = 9.dp).drawBehind {
                            val x = 34.dp.toPx()
                            drawLine(lineColor, Offset(x, 0.dp.toPx()), Offset(x, size.height), 1.dp.toPx())
                        } else Modifier) {
                            group.steps.forEach { step ->
                                val stepExpanded = step.key in expandedSteps
                                ToolStepRow(
                                    step = step,
                                    expanded = stepExpanded,
                                    onToggleExpansion = {
                                        expandedSteps = if (stepExpanded) expandedSteps - step.key else expandedSteps + step.key
                                        if (!grouped) {
                                            expandedGroups = if (stepExpanded) expandedGroups - group.key else (expandedGroups + group.key).distinct()
                                        }
                                    },
                                    onSelectImage = { selectedImage = it },
                                    groupedCall = grouped,
                                    groupedBlock = groupedTimeline,
                                    images = images,
                                    onImageVisible = onImageVisible,
                                )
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
                    ToolScreenshot(selection.image, selection.normalizedClickPosition, Modifier.fillMaxWidth().heightIn(max = 600.dp), images, onImageVisible)
                }
            }
        }
    }
}

@Composable
private fun ToolStepHeader(
    header: ToolStepHeaderState,
    expanded: Boolean,
    count: Int = 1,
    statusCount: Int? = null,
    groupedCall: Boolean = false,
    groupedBlock: Boolean = false,
    images: Map<ChatImageRequest, ChatImagePresentation>,
    onImageVisible: (ChatImageRequest) -> Unit,
    onToggleExpansion: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onToggleExpansion() }.heightIn(min = if (groupedCall) 40.dp else if (groupedBlock) 53.dp else 48.dp)
            .padding(start = if (groupedCall) 45.dp else 12.dp, end = if (groupedCall) 22.dp else 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!groupedCall) {
            if (header.thumbnail != null) {
                ChatImagePreview(
                    header.thumbnail, Modifier.size(width = 30.dp, height = 42.dp).clip(RoundedCornerShape(5.dp)),
                    backgroundColor = MaterialTheme.colorScheme.surface, images = images, onImageVisible = onImageVisible,
                )
            } else {
                Surface(color = MaterialTheme.colorScheme.surface) { ToolStepIcon(header.kind) }
            }
        }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(header.label, Modifier.weight(1f, fill = false), fontSize = if (groupedCall) 11.sp else 12.sp, lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (count > 1) {
                Surface(shape = RoundedCornerShape(7.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text(count.toString(), Modifier.padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 10.sp, lineHeight = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (header.status != ChatToolStatus.Failed || expanded) {
            val statusText = when (header.status) {
                ChatToolStatus.Failed -> statusCount?.let { "$it failed" } ?: "Failed"
                ChatToolStatus.Running -> statusCount?.let { "$it running" } ?: "Running"
                ChatToolStatus.Complete -> if (statusCount == null && header.thumbnail != null) "Image" else "Done"
            }
            Text(
                statusText,
                fontSize = if (groupedCall) 9.sp else 10.sp,
                color = if (header.status == ChatToolStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
private fun ToolStepRow(
    step: ToolStepState,
    expanded: Boolean,
    onToggleExpansion: () -> Unit,
    onSelectImage: (ToolImage) -> Unit,
    groupedCall: Boolean,
    groupedBlock: Boolean,
    images: Map<ChatImageRequest, ChatImagePresentation>,
    onImageVisible: (ChatImageRequest) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        ToolStepHeader(
            step.header, expanded, groupedCall = groupedCall, groupedBlock = groupedBlock,
            images = images, onImageVisible = onImageVisible, onToggleExpansion = onToggleExpansion,
        )
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(start = if (groupedCall) 75.dp else 42.dp, end = if (groupedCall) 22.dp else 12.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                step.preview?.let { preview ->
                    TextButton(onClick = { onSelectImage(preview) }) {
                        Text(if (step.header.kind == ToolStepKind.Click) "View click" else "Open screenshot")
                    }
                }
                step.header.thumbnail?.let { thumbnail ->
                    Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable { onSelectImage(ToolImage(thumbnail)) }) {
                        ChatImagePreview(
                            thumbnail, Modifier.size(width = 96.dp, height = 144.dp),
                            backgroundColor = MaterialTheme.colorScheme.surface, images = images, onImageVisible = onImageVisible,
                        )
                    }
                }
                step.arguments?.let { ToolDetail("Arguments", it) }
                step.output?.let { ToolDetail("Output", it) }
                step.attachments.forEach { image ->
                    Box(Modifier.clickable { onSelectImage(ToolImage(image)) }) {
                        ChatImagePreview(
                            image, Modifier.size(width = 96.dp, height = 144.dp),
                            backgroundColor = MaterialTheme.colorScheme.surface, images = images, onImageVisible = onImageVisible,
                        )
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

