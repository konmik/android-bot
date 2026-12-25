package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.model.State
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.runtime.ChatRole

private val UserBubbleShape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 6.dp, bottomStart = 18.dp)
private val ChatImageShape = RoundedCornerShape(12.dp)

fun updateSubmittedBubbleHeight(
    current: SubmittedTurnPlacement?,
    itemKey: String,
    height: Int,
): SubmittedTurnPlacement? {
    if (current == null || current.turnKey != itemKey || current.bubbleHeight == height) return current
    return current.copy(bubbleHeight = height)
}

private fun recordMeasuredAssistantMessage(
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    itemKey: String,
    measuredContent: String,
    height: Int,
) {
    val next = measuredContent to height
    if (measuredMessages[itemKey] != next) measuredMessages[itemKey] = next
}

private fun recordSettledReplyRow(
    settledReplyRows: MutableMap<String, String>,
    itemKey: String,
    expected: String,
) {
    if (settledReplyRows[itemKey] != expected) settledReplyRows[itemKey] = expected
}

private fun handleUserHeightMeasured(
    itemKey: String,
    height: Int,
    inReservedTurn: Boolean,
    recordReserved: (String, Int) -> Unit,
    updateSubmission: (String, Int) -> Unit,
) {
    if (inReservedTurn) recordReserved(itemKey, height)
    updateSubmission(itemKey, height)
}

private fun handleAssistantContentPlaced(
    itemKey: String,
    expectedText: String,
    measuredContent: String,
    height: Int,
    trackInitialOrNewest: Boolean,
    inReservedTurn: Boolean,
    trackReveal: Boolean,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    settledReplyRows: MutableMap<String, String>,
    recordReserved: (String, Int) -> Unit,
) {
    if (trackInitialOrNewest) recordMeasuredAssistantMessage(measuredMessages, itemKey, measuredContent, height)
    if (inReservedTurn) recordReserved(itemKey, height)
    if (trackReveal && measuredContent == expectedText) recordSettledReplyRow(settledReplyRows, itemKey, expectedText)
}

private fun handleImagePlaced(
    itemKey: String,
    row: ChatTimelineRow.Image,
    height: Int,
    inReservedTurn: Boolean,
    trackReveal: Boolean,
    settledReplyRows: MutableMap<String, String>,
    recordReserved: (String, Int) -> Unit,
    updateSubmission: (String, Int) -> Unit,
) {
    if (inReservedTurn) recordReserved(itemKey, height)
    if (row.role == ChatRole.User) updateSubmission(itemKey, height)
    if (trackReveal) recordSettledReplyRow(settledReplyRows, itemKey, row.image.path)
}

@Composable
fun ChatTimelineEntryRow(
    entry: ChatListRow,
    reservedRowKeys: Set<String>,
    submittedPlacement: SubmittedTurnPlacement?,
    useReverseHistoryLayout: Boolean,
    newestRowKey: String?,
    revealRowKeys: Set<String>,
    messageTextStyle: TextStyle,
    parsedMessages: MutableMap<String, State.Success>,
    newestMarkdownState: State?,
    markdownComponents: MarkdownComponents,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    settledReplyRows: MutableMap<String, String>,
    onRecordReservedRowHeight: (String, Int) -> Unit,
    onUpdateSubmissionBubbleHeight: (String, Int) -> Unit,
) {
    val item = entry.item
    val inReservedTurn = item.key in reservedRowKeys
    val rowPaddingModifier = if (entry.isLastInTurn) Modifier else Modifier.padding(bottom = 4.dp)
    when (val row = item.row) {
        is ChatTimelineRow.Message -> ChatMessageEntryRow(
            itemKey = item.key,
            row = row,
            inReservedTurn = inReservedTurn,
            submittedPlacement = submittedPlacement,
            useReverseHistoryLayout = useReverseHistoryLayout,
            newestRowKey = newestRowKey,
            revealRowKeys = revealRowKeys,
            messageTextStyle = messageTextStyle,
            parsedMessages = parsedMessages,
            newestMarkdownState = newestMarkdownState,
            markdownComponents = markdownComponents,
            measuredMessages = measuredMessages,
            settledReplyRows = settledReplyRows,
            rowPaddingModifier = rowPaddingModifier,
            onRecordReservedRowHeight = onRecordReservedRowHeight,
            onUpdateSubmissionBubbleHeight = onUpdateSubmissionBubbleHeight,
        )
        is ChatTimelineRow.Image -> ChatImageEntryRow(
            itemKey = item.key,
            row = row,
            inReservedTurn = inReservedTurn,
            submittedPlacement = submittedPlacement,
            revealRowKeys = revealRowKeys,
            settledReplyRows = settledReplyRows,
            rowPaddingModifier = rowPaddingModifier,
            onRecordReservedRowHeight = onRecordReservedRowHeight,
            onUpdateSubmissionBubbleHeight = onUpdateSubmissionBubbleHeight,
        )
        is ChatTimelineRow.Tools -> ChatToolsEntryRow(
            itemKey = item.key,
            row = row,
            inReservedTurn = inReservedTurn,
            rowPaddingModifier = rowPaddingModifier,
            onRecordReservedRowHeight = onRecordReservedRowHeight,
        )
    }
}

@Composable
private fun ChatMessageEntryRow(
    itemKey: String,
    row: ChatTimelineRow.Message,
    inReservedTurn: Boolean,
    submittedPlacement: SubmittedTurnPlacement?,
    useReverseHistoryLayout: Boolean,
    newestRowKey: String?,
    revealRowKeys: Set<String>,
    messageTextStyle: TextStyle,
    parsedMessages: MutableMap<String, State.Success>,
    newestMarkdownState: State?,
    markdownComponents: MarkdownComponents,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    settledReplyRows: MutableMap<String, String>,
    rowPaddingModifier: Modifier,
    onRecordReservedRowHeight: (String, Int) -> Unit,
    onUpdateSubmissionBubbleHeight: (String, Int) -> Unit,
) {
    if (row.role == ChatRole.User) {
        val measureUserBubble = inReservedTurn || submittedPlacement?.turnKey == itemKey
        UserMessageRow(
            text = row.text,
            textStyle = messageTextStyle,
            modifier = rowPaddingModifier,
            onHeightMeasured = if (measureUserBubble) { height ->
                handleUserHeightMeasured(
                    itemKey,
                    height,
                    inReservedTurn,
                    onRecordReservedRowHeight,
                    onUpdateSubmissionBubbleHeight,
                )
            } else null,
        )
    } else {
        ChatAssistantMessageEntry(
            itemKey = itemKey,
            text = row.text,
            inReservedTurn = inReservedTurn,
            useReverseHistoryLayout = useReverseHistoryLayout,
            newestRowKey = newestRowKey,
            revealRowKeys = revealRowKeys,
            parsedMessages = parsedMessages,
            newestMarkdownState = newestMarkdownState,
            markdownComponents = markdownComponents,
            measuredMessages = measuredMessages,
            settledReplyRows = settledReplyRows,
            rowPaddingModifier = rowPaddingModifier,
            onRecordReservedRowHeight = onRecordReservedRowHeight,
        )
    }
}

@Composable
private fun ChatAssistantMessageEntry(
    itemKey: String,
    text: String,
    inReservedTurn: Boolean,
    useReverseHistoryLayout: Boolean,
    newestRowKey: String?,
    revealRowKeys: Set<String>,
    parsedMessages: MutableMap<String, State.Success>,
    newestMarkdownState: State?,
    markdownComponents: MarkdownComponents,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    settledReplyRows: MutableMap<String, String>,
    rowPaddingModifier: Modifier,
    onRecordReservedRowHeight: (String, Int) -> Unit,
) {
    val trackInitialOrNewest = useReverseHistoryLayout || itemKey == newestRowKey
    val trackReveal = itemKey in revealRowKeys
    val placementListener = if (trackInitialOrNewest || inReservedTurn || trackReveal) {
        AssistantContentPlacementListener { measuredContent, height ->
            handleAssistantContentPlaced(
                itemKey,
                text,
                measuredContent,
                height,
                trackInitialOrNewest,
                inReservedTurn,
                trackReveal,
                measuredMessages,
                settledReplyRows,
                onRecordReservedRowHeight,
            )
        }
    } else null
    AssistantMarkdownRow(
        itemKey = itemKey,
        content = text,
        parsedMessages = parsedMessages,
        newestMarkdownState = if (itemKey == newestRowKey) newestMarkdownState else null,
        parseImmediately = useReverseHistoryLayout,
        components = markdownComponents,
        modifier = rowPaddingModifier,
        onContentPlaced = placementListener,
    )
}

private fun submittedTurnKey(submittedPlacement: SubmittedTurnPlacement?): String? =
    submittedPlacement?.turnKey

private fun matchesItemKey(turnKey: String?, itemKey: String): Boolean =
    turnKey == itemKey

private fun isSubmittedUserImage(
    role: ChatRole,
    submittedPlacement: SubmittedTurnPlacement?,
    itemKey: String,
): Boolean {
    if (role != ChatRole.User) return false
    return matchesItemKey(submittedTurnKey(submittedPlacement), itemKey)
}

private fun shouldMeasureUnreservedImage(trackReveal: Boolean, submittedUserImage: Boolean): Boolean {
    if (trackReveal) return true
    return submittedUserImage
}

private fun shouldMeasureChatImage(
    inReservedTurn: Boolean,
    trackReveal: Boolean,
    submittedUserImage: Boolean,
): Boolean {
    if (inReservedTurn) return true
    return shouldMeasureUnreservedImage(trackReveal, submittedUserImage)
}

private fun chatImageAlignment(role: ChatRole): Alignment =
    if (role == ChatRole.User) Alignment.CenterEnd else Alignment.CenterStart

private fun chatImagePlacementModifier(measureImage: Boolean, onHeight: (Int) -> Unit): Modifier =
    if (measureImage) Modifier.onPlaced { onHeight(it.size.height) } else Modifier

@Composable
private fun ChatImageEntryRow(
    itemKey: String,
    row: ChatTimelineRow.Image,
    inReservedTurn: Boolean,
    submittedPlacement: SubmittedTurnPlacement?,
    revealRowKeys: Set<String>,
    settledReplyRows: MutableMap<String, String>,
    rowPaddingModifier: Modifier,
    onRecordReservedRowHeight: (String, Int) -> Unit,
    onUpdateSubmissionBubbleHeight: (String, Int) -> Unit,
) {
    val trackReveal = itemKey in revealRowKeys
    val measureImage = shouldMeasureChatImage(
        inReservedTurn = inReservedTurn,
        trackReveal = trackReveal,
        submittedUserImage = isSubmittedUserImage(row.role, submittedPlacement, itemKey),
    )
    val placementModifier = chatImagePlacementModifier(measureImage) { height ->
        handleImagePlaced(
            itemKey,
            row,
            height,
            inReservedTurn,
            trackReveal,
            settledReplyRows,
            onRecordReservedRowHeight,
            onUpdateSubmissionBubbleHeight,
        )
    }
    Box(rowPaddingModifier.fillMaxWidth(), contentAlignment = chatImageAlignment(row.role)) {
        ChatImagePreview(
            row.image,
            Modifier.heightIn(max = 240.dp).clip(ChatImageShape).then(placementModifier),
            backgroundColor = MaterialTheme.colorScheme.background,
        )
    }
}

@Composable
private fun ChatToolsEntryRow(
    itemKey: String,
    row: ChatTimelineRow.Tools,
    inReservedTurn: Boolean,
    rowPaddingModifier: Modifier,
    onRecordReservedRowHeight: (String, Int) -> Unit,
) {
    val placementModifier = if (inReservedTurn) {
        Modifier.onPlaced { coordinates ->
            onRecordReservedRowHeight(itemKey, coordinates.size.height)
        }
    } else Modifier
    Box(rowPaddingModifier.fillMaxWidth().then(placementModifier)) {
        ToolTimeline(row.timeline)
    }
}

@Composable
private fun UserMessageRow(
    text: String,
    textStyle: TextStyle,
    modifier: Modifier = Modifier,
    onHeightMeasured: ((Int) -> Unit)? = null,
) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            modifier = Modifier.padding(start = 36.dp).then(
                if (onHeightMeasured != null) Modifier.onPlaced { onHeightMeasured(it.size.height) } else Modifier,
            ),
            shape = UserBubbleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            SelectionContainer {
                Text(
                    text.ifEmpty { stringResource(R.string.chat_empty_message_fallback) },
                    modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp),
                    style = textStyle,
                )
            }
        }
    }
}
