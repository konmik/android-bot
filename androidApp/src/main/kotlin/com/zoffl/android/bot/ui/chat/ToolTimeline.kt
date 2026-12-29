package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zoffl.android.bot.R
import com.zoffl.android.bot.stateful.chat.ChatToolStatus
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.asString

private val TimelineCardShape = RoundedCornerShape(16.dp)
private val TimelineThumbnailShape = RoundedCornerShape(5.dp)
private val TimelineExpandedThumbnailShape = RoundedCornerShape(10.dp)
private val TimelineBadgeShape = RoundedCornerShape(7.dp)
private val TimelineDetailShape = RoundedCornerShape(8.dp)
private val TimelineDialogShape = RoundedCornerShape(20.dp)

private fun toggleListItem(items: List<String>, key: String, expanded: Boolean): List<String> =
    if (expanded) items - key else items + key

private fun toggleDistinctItem(items: List<String>, key: String, expanded: Boolean): List<String> =
    if (expanded) items - key else (items + key).distinct()

private fun shouldShowGroupDivider(groupedTimeline: Boolean, index: Int): Boolean =
    groupedTimeline && index > 0

private fun shouldShowGroupConnector(groupedTimeline: Boolean, index: Int, lastIndex: Int): Boolean =
    !groupedTimeline && index < lastIndex

private fun shouldShowGroupSteps(grouped: Boolean, expanded: Boolean): Boolean =
    !grouped || expanded

private fun countMatchingStatus(steps: List<ToolStepState>, status: ChatToolStatus): Int =
    steps.count { it.header.status == status }

private fun Modifier.timelineConnector(lineColor: Color): Modifier = drawWithCache {
    val x = 22.dp.toPx()
    val start = Offset(x, 30.dp.toPx())
    val end = Offset(x, size.height + 16.dp.toPx())
    val strokeWidth = 1.dp.toPx()
    onDrawBehind {
        drawLine(lineColor, start, end, strokeWidth)
    }
}

private fun Modifier.groupedStepsLine(lineColor: Color): Modifier = padding(bottom = 9.dp).drawWithCache {
    val x = 34.dp.toPx()
    val start = Offset(x, 0f)
    val end = Offset(x, size.height)
    val strokeWidth = 1.dp.toPx()
    onDrawBehind {
        drawLine(lineColor, start, end, strokeWidth)
    }
}

private fun toolStepHeaderMinHeight(groupedCall: Boolean, groupedBlock: Boolean): Dp = when {
    groupedCall -> 40.dp
    groupedBlock -> 53.dp
    else -> 48.dp
}

private fun toolStepHeaderPadding(groupedCall: Boolean): PaddingValues =
    if (groupedCall) PaddingValues(start = 45.dp, end = 22.dp, top = 8.dp, bottom = 8.dp)
    else PaddingValues(horizontal = 12.dp, vertical = 8.dp)

private fun shouldShowToolStatus(status: ChatToolStatus, expanded: Boolean): Boolean =
    status != ChatToolStatus.Failed || expanded

@Composable
private fun failedStatusText(statusCount: Int?): String =
    if (statusCount != null) pluralStringResource(R.plurals.tool_status_failed_count, statusCount, statusCount) else stringResource(R.string.tool_status_failed)

@Composable
private fun runningStatusText(statusCount: Int?): String =
    if (statusCount != null) pluralStringResource(R.plurals.tool_status_running_count, statusCount, statusCount) else stringResource(R.string.tool_status_running)

@Composable
private fun completeStatusText(statusCount: Int?, hasThumbnail: Boolean): String =
    if (statusCount == null && hasThumbnail) stringResource(R.string.tool_status_image) else stringResource(R.string.tool_status_done)

@Composable
private fun toolStepStatusText(status: ChatToolStatus, statusCount: Int?, hasThumbnail: Boolean): String =
    when (status) {
        ChatToolStatus.Failed -> failedStatusText(statusCount)
        ChatToolStatus.Running -> runningStatusText(statusCount)
        ChatToolStatus.Complete -> completeStatusText(statusCount, hasThumbnail)
    }

@Composable
fun ToolTimeline(timeline: ToolTimelineState) {
    var expandedSteps by rememberSaveable { mutableStateOf(listOf<String>()) }
    var expandedGroups by rememberSaveable { mutableStateOf(listOf<String>()) }
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    val borderColor = lineColor.copy(alpha = 0.65f)
    val cardBorder = remember(borderColor) { BorderStroke(1.dp, borderColor) }
    val groupedTimeline = timeline.groups.any { it.header != null }
    var selectedImage by remember { mutableStateOf<ToolImage?>(null) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = TimelineCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = cardBorder,
    ) {
        Column(if (groupedTimeline) Modifier else Modifier.padding(vertical = 4.dp)) {
            timeline.groups.forEachIndexed { index, group ->
                if (shouldShowGroupDivider(groupedTimeline, index)) HorizontalDivider(color = borderColor)
                ToolTimelineGroup(
                    group = group,
                    showConnector = shouldShowGroupConnector(groupedTimeline, index, timeline.groups.lastIndex),
                    groupedTimeline = groupedTimeline,
                    expandedSteps = expandedSteps,
                    expandedGroups = expandedGroups,
                    lineColor = lineColor,
                    onToggleGroup = { groupKey, expanded ->
                        expandedGroups = toggleListItem(expandedGroups, groupKey, expanded)
                    },
                    onToggleStep = { groupKey, stepKey, grouped, stepExpanded ->
                        expandedSteps = toggleListItem(expandedSteps, stepKey, stepExpanded)
                        if (!grouped) {
                            expandedGroups = toggleDistinctItem(expandedGroups, groupKey, stepExpanded)
                        }
                    },
                    onSelectImage = { selectedImage = it },
                )
            }
        }
    }
    selectedImage?.let { selection ->
        Dialog(onDismissRequest = { selectedImage = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxWidth().padding(16.dp), shape = TimelineDialogShape) {
                Column(Modifier.padding(12.dp)) {
                    AppOutlinedButton(onClick = { selectedImage = null }) { Text(stringResource(R.string.tool_close_preview)) }
                    ToolScreenshot(selection.image, selection.normalizedClickPosition, Modifier.fillMaxWidth().heightIn(max = 600.dp))
                }
            }
        }
    }
}

@Composable
private fun ToolTimelineGroup(
    group: ToolStepGroupState,
    showConnector: Boolean,
    groupedTimeline: Boolean,
    expandedSteps: List<String>,
    expandedGroups: List<String>,
    lineColor: Color,
    onToggleGroup: (String, Boolean) -> Unit,
    onToggleStep: (String, String, Boolean, Boolean) -> Unit,
    onSelectImage: (ToolImage) -> Unit,
) {
    val grouped = group.header != null
    val expanded = group.key in expandedGroups
    val connectorModifier = if (showConnector) Modifier.timelineConnector(lineColor) else Modifier
    Column(Modifier.fillMaxWidth().then(connectorModifier)) {
        group.header?.let { header ->
            ToolStepHeader(
                header = header,
                expanded = expanded,
                count = group.steps.size,
                statusCount = countMatchingStatus(group.steps, header.status),
                groupedBlock = true,
            ) {
                onToggleGroup(group.key, expanded)
            }
        }
        if (shouldShowGroupSteps(grouped, expanded)) {
            ToolTimelineGroupSteps(
                group = group,
                grouped = grouped,
                groupedTimeline = groupedTimeline,
                expandedSteps = expandedSteps,
                lineColor = lineColor,
                onToggleStep = { stepKey, stepExpanded -> onToggleStep(group.key, stepKey, grouped, stepExpanded) },
                onSelectImage = onSelectImage,
            )
        }
    }
}

@Composable
private fun ToolTimelineGroupSteps(
    group: ToolStepGroupState,
    grouped: Boolean,
    groupedTimeline: Boolean,
    expandedSteps: List<String>,
    lineColor: Color,
    onToggleStep: (String, Boolean) -> Unit,
    onSelectImage: (ToolImage) -> Unit,
) {
    val modifier = if (grouped) Modifier.groupedStepsLine(lineColor) else Modifier
    Column(modifier) {
        group.steps.forEach { step ->
            val stepExpanded = step.key in expandedSteps
            ToolStepRow(
                step = step,
                expanded = stepExpanded,
                onToggleExpansion = { onToggleStep(step.key, stepExpanded) },
                onSelectImage = onSelectImage,
                groupedCall = grouped,
                groupedBlock = groupedTimeline,
            )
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
    onToggleExpansion: () -> Unit,
) {
    val labelFontSize = if (groupedCall) 11.sp else 12.sp
    Row(
        Modifier.fillMaxWidth()
            .clickable { onToggleExpansion() }
            .heightIn(min = toolStepHeaderMinHeight(groupedCall, groupedBlock))
            .padding(toolStepHeaderPadding(groupedCall)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!groupedCall) ToolStepLeading(header)
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                header.label.asString(),
                Modifier.weight(1f, fill = false),
                fontSize = labelFontSize,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (count > 1) ToolStepCountBadge(count)
        }
        if (shouldShowToolStatus(header.status, expanded)) {
            ToolStepStatusLabel(header, statusCount, groupedCall)
        }
        ToolStepChevron(expanded)
    }
}

@Composable
private fun ToolStepLeading(header: ToolStepHeaderState) {
    val thumbnail = header.thumbnail
    if (thumbnail != null) {
        ChatImageThumbnail(
            thumbnail,
            Modifier.size(width = 30.dp, height = 42.dp).clip(TimelineThumbnailShape),
            maxDimension = 128,
        )
    } else {
        Box(Modifier.background(MaterialTheme.colorScheme.surface)) { ToolStepIcon(header.kind) }
    }
}

@Composable
private fun ToolStepCountBadge(count: Int) {
    Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, TimelineBadgeShape)) {
        Text(
            count.toString(),
            Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            fontSize = 10.sp,
            lineHeight = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ToolStepStatusLabel(
    header: ToolStepHeaderState,
    statusCount: Int?,
    groupedCall: Boolean,
) {
    val statusText = toolStepStatusText(header.status, statusCount, header.thumbnail != null)
    val fontSize = if (groupedCall) 9.sp else 10.sp
    val color = if (header.status == ChatToolStatus.Failed) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(statusText, fontSize = fontSize, color = color)
}

@Composable
private fun ToolStepChevron(expanded: Boolean) {
    val chevronColor = MaterialTheme.colorScheme.onSurfaceVariant
    Spacer(Modifier.size(12.dp).drawWithCache {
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
        val stroke = Stroke(1.dp.toPx())
        onDrawBehind {
            drawPath(path, chevronColor, style = stroke)
        }
    })
}

@Composable
private fun ToolStepRow(
    step: ToolStepState,
    expanded: Boolean,
    onToggleExpansion: () -> Unit,
    onSelectImage: (ToolImage) -> Unit,
    groupedCall: Boolean,
    groupedBlock: Boolean,
) {
    Column(Modifier.fillMaxWidth()) {
        ToolStepHeader(
            step.header, expanded, groupedCall = groupedCall, groupedBlock = groupedBlock,
            onToggleExpansion = onToggleExpansion,
        )
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(start = if (groupedCall) 75.dp else 42.dp, end = if (groupedCall) 22.dp else 12.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                step.clickPreview?.let { preview ->
                    AppOutlinedButton(onClick = { onSelectImage(preview) }) {
                        Text(stringResource(R.string.tool_view_click))
                    }
                }
                step.header.thumbnail?.let { thumbnail ->
                    val screenshotPreviewLabel = stringResource(R.string.tool_screenshot_preview)
                    Box(
                        Modifier
                            .clip(TimelineExpandedThumbnailShape)
                            .semantics { contentDescription = screenshotPreviewLabel }
                            .clickable { onSelectImage(ToolImage(thumbnail)) },
                    ) {
                        ChatImageThumbnail(
                            thumbnail,
                            Modifier.size(width = 96.dp, height = 144.dp),
                            maxDimension = 320,
                        )
                    }
                }
                step.arguments?.let { ToolDetail(stringResource(R.string.tool_arguments), it) }
                step.output?.let { ToolDetail(stringResource(R.string.tool_output), it) }
                step.attachments.forEach { image ->
                    Box(Modifier.clickable { onSelectImage(ToolImage(image)) }) {
                        ChatImageThumbnail(
                            image,
                            Modifier.size(width = 96.dp, height = 144.dp),
                            maxDimension = 320,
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
        Surface(shape = TimelineDetailShape, color = MaterialTheme.colorScheme.surfaceContainerLow) {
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
    Spacer(Modifier.size(20.dp).drawWithCache {
        val path = Path().apply {
            when (kind) {
                ToolStepKind.Command -> { moveTo(4f, 6f); lineTo(9f, 12f); lineTo(4f, 18f); moveTo(12f, 18f); lineTo(20f, 18f) }
                ToolStepKind.Screenshot -> { moveTo(7f, 3f); lineTo(4f, 3f); lineTo(4f, 8f); moveTo(17f, 3f); lineTo(20f, 3f); lineTo(20f, 8f); moveTo(4f, 16f); lineTo(4f, 21f); lineTo(7f, 21f); moveTo(20f, 16f); lineTo(20f, 21f); lineTo(17f, 21f) }
                ToolStepKind.Click -> { moveTo(7f, 3f); lineTo(7f, 19f); lineTo(11f, 15f); lineTo(15f, 22f); lineTo(18f, 20f); lineTo(14f, 13f); lineTo(20f, 12f); close() }
                ToolStepKind.Phone -> { moveTo(7f, 3f); lineTo(17f, 3f); lineTo(17f, 21f); lineTo(7f, 21f); close(); moveTo(11f, 18f); lineTo(13f, 18f) }
            }
        }
        val stroke = Stroke(1.6f)
        val scaleX = size.width / 24f
        val scaleY = size.height / 24f
        onDrawBehind {
            scale(scaleX, scaleY, pivot = Offset.Zero) {
                drawPath(path, color, style = stroke)
            }
        }
    })
}

