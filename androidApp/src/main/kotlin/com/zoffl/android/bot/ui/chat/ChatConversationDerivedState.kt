package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.gateway.runtime.ChatRole

data class ChatViewportMetrics(
    val topClearance: Dp,
    val measuredBottomClearance: Dp,
    val preserveComposerClearance: Boolean,
    val bottomClearance: Dp,
    val measuredMiddleOffset: Int,
    val reservedSpacerHeight: Dp,
    val showReservedSpacer: Boolean,
    val expectedItemCount: Int,
)

fun buildChronologicalRows(turns: List<ChatTurn>): List<ChatListRow> =
    turns.flatMap(::buildTurnRows)

private fun buildTurnRows(turn: ChatTurn): List<ChatListRow> {
    val lastIndex = turn.rows.lastIndex
    return turn.rows.mapIndexed { index, item -> ChatListRow(item, turn.key, index == lastIndex) }
}

fun lastRowKey(rows: List<ChatListRow>): String? =
    rows.lastOrNull()?.item?.key

fun firstRowKey(rows: List<ChatListRow>): String? =
    rows.firstOrNull()?.item?.key

private fun rowRole(row: ChatTimelineRow): ChatRole? = when (row) {
    is ChatTimelineRow.Message -> row.role
    is ChatTimelineRow.Image -> row.role
    is ChatTimelineRow.Tools -> null
}

private fun isUserTurn(turn: ChatTurn): Boolean =
    rowRole(turn.rows.first().row) == ChatRole.User

fun findNewestUserTurnKey(turns: List<ChatTurn>): String? =
    turns.lastOrNull(::isUserTurn)?.key

private fun hasSubmittedTurnOrdering(
    chronologicalRows: List<ChatListRow>,
    previousNewestRowKey: String?,
    newestUserTurnKey: String,
): Boolean {
    val previousTailRowIndex = chronologicalRows.indexOfFirst { it.item.key == previousNewestRowKey }
    val newUserRowIndex = chronologicalRows.indexOfFirst { it.item.key == newestUserTurnKey }
    return previousTailRowIndex in 0..<newUserRowIndex
}

private fun isConfirmedSubmittedTurn(
    chronologicalRows: List<ChatListRow>,
    previousNewestRowKey: String?,
    newestUserTurnKey: String,
    awaitingSubmittedTurn: Boolean,
): Boolean = awaitingSubmittedTurn || hasSubmittedTurnOrdering(chronologicalRows, previousNewestRowKey, newestUserTurnKey)

fun detectNewSubmittedTurn(
    chronologicalRows: List<ChatListRow>,
    previousNewestRowKey: String?,
    newestUserTurnKey: String?,
    previousUserTurnKey: String?,
    awaitingSubmittedTurn: Boolean,
): Boolean = newestUserTurnKey != null && newestUserTurnKey != previousUserTurnKey &&
    isConfirmedSubmittedTurn(chronologicalRows, previousNewestRowKey, newestUserTurnKey, awaitingSubmittedTurn)

fun resolveReservedTurnKey(
    newestUserTurnKey: String?,
    hasNewSubmittedTurn: Boolean,
    reserveLatestTurn: Boolean,
): String? = newestUserTurnKey.takeIf { hasNewSubmittedTurn || reserveLatestTurn }

fun findReservedTurnRows(turns: List<ChatTurn>, reservedTurnKey: String?): List<ChatTimelineItem> {
    if (reservedTurnKey == null) return emptyList()
    return turns.lastOrNull { it.key == reservedTurnKey }?.rows.orEmpty()
}

fun timelineRowKeySet(rows: List<ChatTimelineItem>): Set<String> =
    rows.mapTo(hashSetOf()) { it.key }

fun turnRowKeySet(turn: ChatTurn?): Set<String> =
    if (turn == null) emptySet() else timelineRowKeySet(turn.rows)

fun replyRowKeySet(reply: CompletedReply?): Set<String> =
    if (reply == null) emptySet() else timelineRowKeySet(reply.rows)

fun shouldUseReverseHistoryLayout(positioningInitialHistory: Boolean, hasNewSubmittedTurn: Boolean): Boolean =
    positioningInitialHistory && !hasNewSubmittedTurn

fun orderDisplayedRows(chronologicalRows: List<ChatListRow>, useReverseHistoryLayout: Boolean): List<ChatListRow> =
    if (useReverseHistoryLayout) chronologicalRows.asReversed() else chronologicalRows

fun completedMessageIdOf(history: ChatHistoryState): String? =
    history.completedAssistantMessage?.messageId

fun completedDurableIdOf(history: ChatHistoryState): String? =
    history.completedAssistantMessage?.durableId

fun isNewestCompletedReply(completedMessageId: String?, chronologicalRows: List<ChatListRow>): Boolean {
    if (completedMessageId == null) return false
    val lastItem = chronologicalRows.lastOrNull()?.item ?: return false
    return chatMessageKey(lastItem) == "message:$completedMessageId"
}

private fun isAssistantTimelineRow(row: ChatTimelineRow): Boolean =
    rowRole(row) == ChatRole.Assistant

private fun matchesCompletedAssistantRow(item: ChatTimelineItem, completedMessageId: String): Boolean =
    chatMessageKey(item) == "message:$completedMessageId" && isAssistantTimelineRow(item.row)

fun findCompletedReply(completedMessageId: String?, latestTurn: ChatTurn?): CompletedReply? {
    if (completedMessageId == null || latestTurn == null) return null
    val rows = latestTurn.rows.filter { matchesCompletedAssistantRow(it, completedMessageId) }
    return if (rows.isEmpty()) null else CompletedReply(latestTurn.key, rows)
}

fun findNewestAssistantMessage(rows: List<ChatListRow>): ChatTimelineRow.Message? {
    val message = rows.lastOrNull()?.item?.row as? ChatTimelineRow.Message ?: return null
    return if (message.role == ChatRole.Assistant) message else null
}

fun currentInitialReverseLayout(useReverseHistoryLayout: Boolean, listState: LazyListState): LazyListLayoutInfo? =
    if (useReverseHistoryLayout) listState.layoutInfo else null

fun layoutViewportSize(layout: LazyListLayoutInfo?): IntSize? =
    layout?.viewportSize

private fun isVisibleAssistantRowMeasured(
    item: ChatTimelineItem?,
    measuredMessages: Map<String, Pair<String, Int>>,
): Boolean {
    val row = item?.row as? ChatTimelineRow.Message ?: return true
    return isAssistantTextMeasured(row, item.key, measuredMessages)
}

private fun isAssistantTextMeasured(
    row: ChatTimelineRow.Message,
    key: String,
    measuredMessages: Map<String, Pair<String, Int>>,
): Boolean = (row.role != ChatRole.Assistant) or (measuredMessages[key]?.first == row.text)

fun areInitialRowMeasurementsReady(
    initialReverseLayout: LazyListLayoutInfo?,
    displayedRows: List<ChatListRow>,
    measuredMessages: Map<String, Pair<String, Int>>,
): Boolean = initialReverseLayout != null && initialReverseLayout.visibleItemsInfo.isNotEmpty() &&
    initialReverseLayout.visibleItemsInfo.all { visible ->
        isVisibleAssistantRowMeasured(displayedRows.getOrNull(visible.index)?.item, measuredMessages)
    }

fun isNewestAssistantMeasured(
    newestAssistant: ChatTimelineRow.Message?,
    newestRowKey: String?,
    measuredMessages: Map<String, Pair<String, Int>>,
): Boolean = newestAssistant == null || measuredMessages[newestRowKey]?.first == newestAssistant.text

fun shouldSwitchFromInitialLayout(initialLayoutSettled: Boolean, initialRowMeasurementsReady: Boolean): Boolean =
    initialLayoutSettled && initialRowMeasurementsReady

fun shouldPreserveComposerClearance(
    awaitingSubmittedTurn: Boolean,
    hasNewSubmittedTurn: Boolean,
    hasError: Boolean,
): Boolean = awaitingSubmittedTurn && !hasNewSubmittedTurn && !hasError

private fun resolveBottomClearance(
    preserveComposerClearance: Boolean,
    previousBottomClearance: Dp?,
    measuredBottomClearance: Dp,
): Dp {
    if (!preserveComposerClearance) return measuredBottomClearance
    return previousBottomClearance ?: measuredBottomClearance
}

private fun resolveReservedBubbleHeight(
    submittedPlacement: SubmittedTurnPlacement?,
    reservedTurnKey: String?,
    reservedRowHeights: Map<String, Int>,
): Int {
    val submitted = submittedPlacement?.bubbleHeight
    if (submitted != null) return submitted
    return if (reservedTurnKey == null) 0 else reservedRowHeights[reservedTurnKey] ?: 0
}

fun chatTurnsOf(content: ChatContentState): List<ChatTurn> =
    (content as? ChatContentState.Messages)?.timeline?.turns.orEmpty()

private fun isFirstTurnReserved(
    reservedTurnKey: String?,
    history: ChatHistoryState,
): Boolean = !history.hasOlderMessages && reservedTurnKey == chatTurnsOf(history.content).firstOrNull()?.key

private fun computeReservedTurnMinimumHeight(
    turnMinimumHeight: Dp,
    firstTurnReserved: Boolean,
    reservedBubbleHeight: Int,
    measuredMiddleOffset: Int,
    density: Density,
): Dp {
    if (firstTurnReserved) return turnMinimumHeight
    return turnMinimumHeight + with(density) { (reservedBubbleHeight - measuredMiddleOffset).coerceAtLeast(0).toDp() }
}

private fun sumReservedRowsHeightPx(
    reservedTurnRows: List<ChatTimelineItem>,
    reservedRowHeights: Map<String, Int>,
    density: Density,
): Int {
    val contentHeight = reservedTurnRows.sumOf { reservedRowHeights[it.key] ?: 0 }
    val gaps = (reservedTurnRows.size - 1).coerceAtLeast(0) * with(density) { 20.dp.roundToPx() }
    return contentHeight + gaps
}

private fun computeReservedSpacerHeight(
    reservedTurnKey: String?,
    useReverseHistoryLayout: Boolean,
    reservedTurnMinimumHeight: Dp,
    reservedTurnRows: List<ChatTimelineItem>,
    reservedRowHeights: Map<String, Int>,
    density: Density,
): Dp {
    if (reservedTurnKey == null || useReverseHistoryLayout) return 0.dp
    val rowsHeightPx = sumReservedRowsHeightPx(reservedTurnRows, reservedRowHeights, density)
    val remainingPx = with(density) { reservedTurnMinimumHeight.roundToPx() } - rowsHeightPx - with(density) { 16.dp.roundToPx() }
    return with(density) { remainingPx.coerceAtLeast(0).toDp() }
}

private fun countExtraListItems(hasOlderMessages: Boolean, showReservedSpacer: Boolean): Int {
    val older = if (hasOlderMessages) 1 else 0
    val spacer = if (showReservedSpacer) 1 else 0
    return older + spacer
}

fun computeChatViewportMetrics(
    maxHeight: Dp,
    barPadding: PaddingValues,
    density: Density,
    previousBottomClearance: Dp?,
    awaitingSubmittedTurn: Boolean,
    hasNewSubmittedTurn: Boolean,
    hasError: Boolean,
    submittedPlacement: SubmittedTurnPlacement?,
    reservedTurnKey: String?,
    reservedTurnRows: List<ChatTimelineItem>,
    reservedRowHeights: Map<String, Int>,
    history: ChatHistoryState,
    useReverseHistoryLayout: Boolean,
    chronologicalRowCount: Int,
): ChatViewportMetrics {
    val topClearance = barPadding.calculateTopPadding() + 16.dp
    val measuredBottomClearance = barPadding.calculateBottomPadding() + 16.dp
    val preserveComposerClearance = shouldPreserveComposerClearance(awaitingSubmittedTurn, hasNewSubmittedTurn, hasError)
    val bottomClearance = resolveBottomClearance(preserveComposerClearance, previousBottomClearance, measuredBottomClearance)
    val turnMinimumHeight = (maxHeight - topClearance - bottomClearance).coerceAtLeast(0.dp)
    val measuredMiddleOffset = with(density) { (turnMinimumHeight / 2).roundToPx() }
    val reservedBubbleHeight = resolveReservedBubbleHeight(submittedPlacement, reservedTurnKey, reservedRowHeights)
    val reservedTurnMinimumHeight = computeReservedTurnMinimumHeight(
        turnMinimumHeight = turnMinimumHeight,
        firstTurnReserved = isFirstTurnReserved(reservedTurnKey, history),
        reservedBubbleHeight = reservedBubbleHeight,
        measuredMiddleOffset = measuredMiddleOffset,
        density = density,
    )
    val reservedSpacerHeight = computeReservedSpacerHeight(
        reservedTurnKey = reservedTurnKey,
        useReverseHistoryLayout = useReverseHistoryLayout,
        reservedTurnMinimumHeight = reservedTurnMinimumHeight,
        reservedTurnRows = reservedTurnRows,
        reservedRowHeights = reservedRowHeights,
        density = density,
    )
    val showReservedSpacer = reservedSpacerHeight > 0.dp
    return ChatViewportMetrics(
        topClearance = topClearance,
        measuredBottomClearance = measuredBottomClearance,
        preserveComposerClearance = preserveComposerClearance,
        bottomClearance = bottomClearance,
        measuredMiddleOffset = measuredMiddleOffset,
        reservedSpacerHeight = reservedSpacerHeight,
        showReservedSpacer = showReservedSpacer,
        expectedItemCount = chronologicalRowCount + countExtraListItems(history.hasOlderMessages, showReservedSpacer),
    )
}

enum class ChatBodyStage {
    Loading,
    Empty,
    Messages,
}

fun resolveChatBodyStage(
    content: ChatContentState,
    hasParsedInstructions: Boolean,
): ChatBodyStage = when (content) {
    is ChatContentState.Messages -> ChatBodyStage.Messages
    ChatContentState.Empty.General -> ChatBodyStage.Empty
    is ChatContentState.Empty.Bot -> resolveBotEmptyStage(content, hasParsedInstructions)
    ChatContentState.Loading, ChatContentState.Failed -> ChatBodyStage.Loading
}

private fun resolveBotEmptyStage(content: ChatContentState.Empty.Bot, hasParsedInstructions: Boolean): ChatBodyStage =
    if (content.instructions == null || hasParsedInstructions) ChatBodyStage.Empty else ChatBodyStage.Loading

fun shouldShowChatLoadingPill(content: ChatContentState, bodyStage: ChatBodyStage): Boolean =
    bodyStage == ChatBodyStage.Loading && content !is ChatContentState.Failed
