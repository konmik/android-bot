package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.node.Ref
import com.mikepenz.markdown.model.State
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.util.UiText
import kotlinx.coroutines.coroutineScope

data class HistoryViewportAnchor(
    val visibleItemKey: String,
    val viewportOffset: Int,
    val firstLoadedItemKey: String?,
    val previousPageRevision: Long,
    val previousHistoryError: UiText?,
    val requestId: Long = 0L,
)

data class SubmittedTurnPlacement(val turnKey: String, val listIndex: Int, val isFirstTurn: Boolean, val bubbleHeight: Int?)

data class CompletedReply(val turnKey: String, val rows: List<ChatTimelineItem>)

data class ChatListRow(val item: ChatTimelineItem, val turnKey: String, val isLastInTurn: Boolean)

data class ChatScrollState(
    val previouslyAtTail: Boolean = false,
    val followingReplies: Boolean = true,
    val previousViewportHeight: Int = 0,
)

data class InitialLayoutTransition(val extraTopPaddingPx: Int, val listState: LazyListState)

data class RevealSyncResult(
    val replyToReveal: CompletedReply?,
    val clearRowKeyAwaitingScroll: Boolean,
)

sealed interface HistoryAnchorAction {
    data object Keep : HistoryAnchorAction
    data object Clear : HistoryAnchorAction
    data class ScrollAndClear(val listIndex: Int, val offset: Int) : HistoryAnchorAction
}

suspend fun runSequentially(vararg steps: suspend () -> Unit) = coroutineScope {
    for (step in steps) step()
}

suspend fun awaitFrames(count: Int) = coroutineScope {
    repeat(count) { withFrameNanos { } }
}

fun isInitialLayoutReadyToSettle(useReverseHistoryLayout: Boolean, initialRowMeasurementsReady: Boolean): Boolean =
    useReverseHistoryLayout && initialRowMeasurementsReady

fun shouldTrackHistoryAnchor(useReverseHistoryLayout: Boolean, loadingHistory: Boolean): Boolean =
    !useReverseHistoryLayout && loadingHistory

fun usableViewportHeight(layout: LazyListLayoutInfo): Int =
    layout.viewportSize.height - if (layout.reverseLayout) layout.beforeContentPadding else layout.afterContentPadding

fun isTailItemInView(layout: LazyListLayoutInfo, lastRowListIndex: Int): Boolean {
    if (layout.reverseLayout) return false
    val lastVisible = layout.visibleItemsInfo.lastOrNull() ?: return false
    return lastVisible.index == lastRowListIndex &&
        lastVisible.offset + lastVisible.size <= layout.viewportEndOffset - layout.afterContentPadding
}

private fun isListAtTail(listState: LazyListState, layout: LazyListLayoutInfo, lastRowListIndex: Int): Boolean {
    if (layout.reverseLayout) return !listState.canScrollBackward
    return !listState.canScrollForward || isTailItemInView(layout, lastRowListIndex)
}

private fun isAtRestAtBottom(listState: LazyListState, layout: LazyListLayoutInfo): Boolean =
    !layout.reverseLayout && !listState.canScrollForward && !listState.isScrollInProgress

fun captureScrollSnapshot(listState: LazyListState, lastRowListIndex: Int): Triple<Int, Boolean, Boolean> {
    val layout = listState.layoutInfo
    return Triple(
        usableViewportHeight(layout),
        isListAtTail(listState, layout, lastRowListIndex),
        isAtRestAtBottom(listState, layout),
    )
}

private fun shouldUpdateAtTail(currentViewportHeight: Int, previousViewportHeight: Int): Boolean =
    currentViewportHeight > 0 && currentViewportHeight == previousViewportHeight

fun applyScrollSnapshot(
    current: ChatScrollState,
    currentViewportHeight: Int,
    atTail: Boolean,
    atRestAtBottom: Boolean,
): ChatScrollState = current.copy(
    previouslyAtTail = if (shouldUpdateAtTail(currentViewportHeight, current.previousViewportHeight)) atTail else current.previouslyAtTail,
    followingReplies = atRestAtBottom || current.followingReplies,
)

fun currentScrollState(ref: Ref<ChatScrollState>): ChatScrollState =
    ref.value ?: ChatScrollState()

fun computeInitialLayoutTransition(
    switchFromInitialLayout: Boolean,
    layout: LazyListLayoutInfo?,
): InitialLayoutTransition? {
    if (!switchFromInitialLayout || layout == null) return null
    val topItem = layout.visibleItemsInfo.last()
    val offset = topItem.offset + topItem.size - layout.viewportEndOffset + layout.afterContentPadding
    return InitialLayoutTransition(
        extraTopPaddingPx = (-offset).coerceAtLeast(0),
        listState = LazyListState(layout.totalItemsCount - 1 - topItem.index, offset.coerceAtLeast(0)),
    )
}

fun cacheNewestMarkdown(
    newestRowKey: String?,
    newestMarkdownState: State?,
    newestAssistant: ChatTimelineRow.Message?,
    parsedMessages: MutableMap<String, State.Success>,
) {
    if (newestRowKey == null || newestMarkdownState !is State.Success) return
    if (newestAssistant != null && newestMarkdownState.content == newestAssistant.text) {
        parsedMessages[newestRowKey] = newestMarkdownState
    }
}

fun isStickingToBottom(useReverseHistoryLayout: Boolean, canScrollForward: Boolean): Boolean =
    !useReverseHistoryLayout && !canScrollForward

fun computeNextFollowing(
    hasNewSubmittedTurn: Boolean,
    stickToBottomNow: Boolean,
    isScrollInProgress: Boolean,
    currentFollowing: Boolean,
): Boolean {
    if (hasNewSubmittedTurn) return true
    if (stickToBottomNow && !isScrollInProgress) return true
    return currentFollowing
}

fun syncReplyReveal(
    currentReplyToReveal: CompletedReply?,
    completedReply: CompletedReply?,
    completionId: Any?,
    observedCompletionId: Any?,
    useReverseHistoryLayout: Boolean,
): RevealSyncResult {
    val kept = if (currentReplyToReveal == completedReply) currentReplyToReveal else null
    if (completionId == observedCompletionId || useReverseHistoryLayout) return RevealSyncResult(kept, false)
    return RevealSyncResult(completedReply, completedReply != null)
}

fun resolveAwaitingScrollAfterSync(current: String?, clear: Boolean): String? =
    if (clear) null else current

private fun lastTimelineRow(rows: List<ChatListRow>): ChatTimelineRow? =
    rows.lastOrNull()?.item?.row

private fun isUserRow(row: ChatTimelineRow?): Boolean = when (row) {
    is ChatTimelineRow.Message -> row.role == ChatRole.User
    is ChatTimelineRow.Image -> row.role == ChatRole.User
    else -> false
}

private fun isEligibleForNewestRowScroll(
    replyToReveal: CompletedReply?,
    newestIsCompletedReply: Boolean,
    useReverseHistoryLayout: Boolean,
    reservedTurnKey: String?,
): Boolean = replyToReveal == null && !newestIsCompletedReply && !useReverseHistoryLayout && reservedTurnKey == null

private fun hasNewRowAtBottom(
    newestRowKey: String?,
    previousNewestRowKey: String?,
    stickToBottomNow: Boolean,
): Boolean = newestRowKey != null && newestRowKey != previousNewestRowKey && stickToBottomNow

private fun canFollowNewRow(isStarting: Boolean, isResponding: Boolean, newestIsUser: Boolean): Boolean =
    !isStarting && (!isResponding || newestIsUser)

private fun nextRowKeyAwaitingScroll(
    current: String?,
    eligible: Boolean,
    hasNewAtBottom: Boolean,
    canFollow: Boolean,
    newestRowKey: String?,
): String? = if (eligible && hasNewAtBottom && canFollow) newestRowKey else current

fun computeAwaitingScrollKey(
    current: String?,
    replyToReveal: CompletedReply?,
    newestIsCompletedReply: Boolean,
    useReverseHistoryLayout: Boolean,
    reservedTurnKey: String?,
    newestRowKey: String?,
    previousNewestRowKey: String?,
    stickToBottomNow: Boolean,
    history: ChatHistoryState,
    chronologicalRows: List<ChatListRow>,
): String? = nextRowKeyAwaitingScroll(
    current = current,
    eligible = isEligibleForNewestRowScroll(replyToReveal, newestIsCompletedReply, useReverseHistoryLayout, reservedTurnKey),
    hasNewAtBottom = hasNewRowAtBottom(newestRowKey, previousNewestRowKey, stickToBottomNow),
    canFollow = canFollowNewRow(history.isStarting, history.isResponding, isUserRow(lastTimelineRow(chronologicalRows))),
    newestRowKey = newestRowKey,
)

fun canScrollToAwaitingRow(
    newestAssistantMessageMeasured: Boolean,
    rowKeyAwaitingScroll: String?,
    newestRowKey: String?,
): Boolean = newestAssistantMessageMeasured && rowKeyAwaitingScroll != null && rowKeyAwaitingScroll == newestRowKey

private fun didViewportResize(viewportHeight: Int, previousViewportHeight: Int): Boolean =
    viewportHeight > 0 && previousViewportHeight != 0 && viewportHeight != previousViewportHeight

fun isResizedAtBottom(
    useReverseHistoryLayout: Boolean,
    reservedTurnKey: String?,
    currentScroll: ChatScrollState,
    viewportHeight: Int,
): Boolean = !useReverseHistoryLayout && reservedTurnKey == null &&
    currentScroll.previouslyAtTail && didViewportResize(viewportHeight, currentScroll.previousViewportHeight)

fun tailItemSize(layout: LazyListLayoutInfo, newestRowKey: String?): Int =
    layout.visibleItemsInfo.lastOrNull { it.key == newestRowKey }?.size ?: 0

fun indexOfRowKey(rows: List<ChatListRow>, key: String): Int =
    rows.indexOfFirst { it.item.key == key }

fun listIndexWithOlderHeader(rowIndex: Int, hasOlderMessages: Boolean): Int =
    rowIndex + if (hasOlderMessages) 1 else 0

private fun carriedBubbleHeight(hasNewSubmittedTurn: Boolean, currentPlacement: SubmittedTurnPlacement?): Int? =
    if (hasNewSubmittedTurn) null else currentPlacement?.bubbleHeight

private fun buildSubmittedPlacement(
    key: String,
    hasNewSubmittedTurn: Boolean,
    currentPlacement: SubmittedTurnPlacement?,
    chronologicalRows: List<ChatListRow>,
    hasOlderMessages: Boolean,
): SubmittedTurnPlacement {
    val index = indexOfRowKey(chronologicalRows, key)
    return SubmittedTurnPlacement(
        turnKey = key,
        listIndex = listIndexWithOlderHeader(index, hasOlderMessages),
        isFirstTurn = index == 0 && !hasOlderMessages,
        bubbleHeight = carriedBubbleHeight(hasNewSubmittedTurn, currentPlacement),
    )
}

fun nextSubmittedPlacement(
    newestUserTurnKey: String?,
    hasNewSubmittedTurn: Boolean,
    currentPlacement: SubmittedTurnPlacement?,
    chronologicalRows: List<ChatListRow>,
    hasOlderMessages: Boolean,
): SubmittedTurnPlacement? {
    if (newestUserTurnKey == null) return null
    if (!hasNewSubmittedTurn && currentPlacement == null) return null
    return buildSubmittedPlacement(newestUserTurnKey, hasNewSubmittedTurn, currentPlacement, chronologicalRows, hasOlderMessages)
}

fun computeScrollRequest(
    submittedPlacement: SubmittedTurnPlacement?,
    replyToReveal: CompletedReply?,
    canScrollToNewestRow: Boolean,
    resizedAtBottom: Boolean,
    lastRowListIndex: Int,
    tailSize: Int,
    layout: LazyListLayoutInfo,
): Pair<Int, Int>? {
    if (submittedPlacement != null || replyToReveal != null) return null
    if (canScrollToNewestRow) return lastRowListIndex to tailSize
    if (!resizedAtBottom) return null
    val usableEndOffset = layout.viewportEndOffset - layout.afterContentPadding
    return lastRowListIndex to (tailSize - usableEndOffset.coerceAtMost(0))
}

private fun didScrollForResize(resizedAtBottom: Boolean, scrollRequest: Pair<Int, Int>?): Boolean =
    resizedAtBottom && scrollRequest != null

private fun isAtTailReverseLayout(canScrollBackward: Boolean): Boolean = !canScrollBackward

private fun isTailVisibleOrResized(
    tailInViewNow: Boolean,
    resizedAtBottom: Boolean,
    scrollRequest: Pair<Int, Int>?,
): Boolean {
    if (tailInViewNow) return true
    return didScrollForResize(resizedAtBottom, scrollRequest)
}

private fun isAtTailForwardLayout(
    stickToBottomNow: Boolean,
    tailInViewNow: Boolean,
    resizedAtBottom: Boolean,
    scrollRequest: Pair<Int, Int>?,
): Boolean {
    if (stickToBottomNow) return true
    return isTailVisibleOrResized(tailInViewNow, resizedAtBottom, scrollRequest)
}

fun computePreviouslyAtTail(
    useReverseHistoryLayout: Boolean,
    canScrollBackward: Boolean,
    stickToBottomNow: Boolean,
    tailInViewNow: Boolean,
    resizedAtBottom: Boolean,
    scrollRequest: Pair<Int, Int>?,
): Boolean = if (useReverseHistoryLayout) {
    isAtTailReverseLayout(canScrollBackward)
} else {
    isAtTailForwardLayout(stickToBottomNow, tailInViewNow, resizedAtBottom, scrollRequest)
}

fun computeNextScrollState(
    currentScroll: ChatScrollState,
    viewportHeight: Int,
    previouslyAtTail: Boolean,
    nextFollowing: Boolean,
): ChatScrollState = if (viewportHeight > 0) {
    currentScroll.copy(
        previouslyAtTail = previouslyAtTail,
        followingReplies = nextFollowing,
        previousViewportHeight = viewportHeight,
    )
} else {
    currentScroll.copy(followingReplies = nextFollowing)
}
