package com.zoffl.android.bot.ui.chat

import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.node.Ref
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private sealed interface ReplyRevealScrollAction {
    data object None : ReplyRevealScrollAction
    data class ScrollToItem(val listIndex: Int) : ReplyRevealScrollAction
    data class ScrollBy(val pixels: Float) : ReplyRevealScrollAction
}

fun activeReplyToReveal(pendingReply: CompletedReply?, loadingHistory: Boolean): CompletedReply? =
    if (loadingHistory) null else pendingReply

private fun isSubmissionPending(
    submission: SubmittedTurnPlacement?,
    settledSubmission: Pair<SubmittedTurnPlacement, Int>?,
    measuredMiddleOffset: Int,
): Boolean = submission != null && settledSubmission != (submission to measuredMiddleOffset)

private fun isLayoutBlockedForReveal(
    historyAnchor: HistoryViewportAnchor?,
    listState: LazyListState,
    submission: SubmittedTurnPlacement?,
    settledSubmission: Pair<SubmittedTurnPlacement, Int>?,
    measuredMiddleOffset: Int,
): Boolean = historyAnchor != null || listState.isScrollInProgress ||
    isSubmissionPending(submission, settledSubmission, measuredMiddleOffset)

private fun isLayoutReadyForReveal(layout: LazyListLayoutInfo, expectedItemCount: Int): Boolean =
    !layout.reverseLayout && layout.totalItemsCount == expectedItemCount

private fun isFollowingReplies(scrollStateRef: Ref<ChatScrollState>): Boolean =
    scrollStateRef.value?.followingReplies ?: true

private fun visibleItemsWithKeys(layout: LazyListLayoutInfo, keys: Set<String>): List<LazyListItemInfo> =
    layout.visibleItemsInfo.filter { it.key in keys }

private fun expectedSettledValue(row: ChatTimelineRow): String? =
    if (row is ChatTimelineRow.Message) row.text else expectedNonMessageSettledValue(row)

private fun expectedNonMessageSettledValue(row: ChatTimelineRow): String? =
    if (row is ChatTimelineRow.Image) row.image.path else null

private fun findReplyRow(reply: CompletedReply, visibleKey: Any): ChatTimelineItem? =
    reply.rows.firstOrNull { it.key == visibleKey }

private fun isVisibleReplyItemSettled(
    visibleKey: Any,
    reply: CompletedReply,
    settledReplyRows: Map<String, String>,
): Boolean {
    val rowItem = findReplyRow(reply, visibleKey) ?: return true
    val expected = expectedSettledValue(rowItem.row) ?: return true
    return settledReplyRows[rowItem.key] == expected
}

private fun areVisibleReplyItemsSettled(
    visibleReplyItems: List<LazyListItemInfo>,
    reply: CompletedReply,
    settledReplyRows: Map<String, String>,
): Boolean = visibleReplyItems.all { isVisibleReplyItemSettled(it.key, reply, settledReplyRows) }

private fun revealScrollWhenHidden(
    layout: LazyListLayoutInfo,
    latestTurnRowKeys: Set<String>,
    followingReplies: Boolean,
): Int {
    if (!followingReplies) return 0
    val turnVisible = layout.visibleItemsInfo.any { it.key in latestTurnRowKeys }
    return if (turnVisible) Int.MAX_VALUE else 0
}

private fun itemBottom(item: LazyListItemInfo): Int = item.offset + item.size

private fun minVisibleOffset(items: List<LazyListItemInfo>): Int {
    var result = items.first().offset
    for (item in items) {
        result = min(result, item.offset)
    }
    return result
}

private fun maxVisibleBottom(items: List<LazyListItemInfo>): Int {
    var result = itemBottom(items.first())
    for (item in items) {
        result = max(result, itemBottom(item))
    }
    return result
}

private fun isOffScreen(top: Int, bottom: Int, visibleTop: Int, visibleBottom: Int): Boolean =
    bottom <= visibleTop || top >= visibleBottom

private fun isReplyTailMissing(visibleReplyItems: List<LazyListItemInfo>, lastReplyKey: String): Boolean =
    visibleReplyItems.none { it.key == lastReplyKey }

private fun verticalRevealDelta(top: Int, bottom: Int, visibleTop: Int, visibleBottom: Int): Int = when {
    bottom - top > visibleBottom - visibleTop -> (bottom - visibleBottom).coerceAtLeast(0)
    top < visibleTop -> top - visibleTop
    bottom > visibleBottom -> bottom - visibleBottom
    else -> 0
}

private fun visibleReplyScrollOffset(
    visibleReplyItems: List<LazyListItemInfo>,
    reply: CompletedReply,
    followingReplies: Boolean,
    visibleTop: Int,
    visibleBottom: Int,
): Int {
    val top = minVisibleOffset(visibleReplyItems)
    val bottom = maxVisibleBottom(visibleReplyItems)
    if (!followingReplies && isOffScreen(top, bottom, visibleTop, visibleBottom)) return 0
    if (isReplyTailMissing(visibleReplyItems, reply.rows.last().key)) return Int.MAX_VALUE
    return verticalRevealDelta(top, bottom, visibleTop, visibleBottom)
}

private fun computeVisibleReplyRevealScroll(
    visibleReplyItems: List<LazyListItemInfo>,
    reply: CompletedReply,
    settledReplyRows: Map<String, String>,
    followingReplies: Boolean,
    layout: LazyListLayoutInfo,
    topClearancePx: Int,
    bottomClearancePx: Int,
): Int? {
    if (!areVisibleReplyItemsSettled(visibleReplyItems, reply, settledReplyRows)) return null
    val visibleTop = layout.viewportStartOffset + topClearancePx
    val visibleBottom = layout.viewportEndOffset - bottomClearancePx
    return visibleReplyScrollOffset(visibleReplyItems, reply, followingReplies, visibleTop, visibleBottom)
}

fun computeReplyRevealScroll(
    reply: CompletedReply,
    historyAnchor: HistoryViewportAnchor?,
    listState: LazyListState,
    submission: SubmittedTurnPlacement?,
    settledSubmission: Pair<SubmittedTurnPlacement, Int>?,
    measuredMiddleOffset: Int,
    expectedItemCount: Int,
    scrollStateRef: Ref<ChatScrollState>,
    revealRowKeys: Set<String>,
    latestTurnRowKeys: Set<String>,
    settledReplyRows: Map<String, String>,
    topClearancePx: Int,
    bottomClearancePx: Int,
): Int? {
    if (isLayoutBlockedForReveal(historyAnchor, listState, submission, settledSubmission, measuredMiddleOffset)) return null
    val layout = listState.layoutInfo
    if (!isLayoutReadyForReveal(layout, expectedItemCount)) return null
    val followingReplies = isFollowingReplies(scrollStateRef)
    val visibleReplyItems = visibleItemsWithKeys(layout, revealRowKeys)
    if (visibleReplyItems.isEmpty()) return revealScrollWhenHidden(layout, latestTurnRowKeys, followingReplies)
    return computeVisibleReplyRevealScroll(visibleReplyItems, reply, settledReplyRows, followingReplies, layout, topClearancePx, bottomClearancePx)
}

private fun decideReplyRevealScrollAction(
    scroll: Int,
    reply: CompletedReply,
    chronologicalRows: List<ChatListRow>,
    hasOlderMessages: Boolean,
): ReplyRevealScrollAction = if (scroll == Int.MAX_VALUE) {
    scrollToLastReplyAction(reply, chronologicalRows, hasOlderMessages)
} else {
    scrollByPixelsAction(scroll)
}

private fun scrollToLastReplyAction(
    reply: CompletedReply,
    chronologicalRows: List<ChatListRow>,
    hasOlderMessages: Boolean,
): ReplyRevealScrollAction {
    val lastReplyIndex = indexOfRowKey(chronologicalRows, reply.rows.last().key)
    return if (lastReplyIndex >= 0) {
        ReplyRevealScrollAction.ScrollToItem(listIndexWithOlderHeader(lastReplyIndex, hasOlderMessages))
    } else ReplyRevealScrollAction.None
}

private fun scrollByPixelsAction(scroll: Int): ReplyRevealScrollAction =
    if (scroll != 0) ReplyRevealScrollAction.ScrollBy(scroll.toFloat()) else ReplyRevealScrollAction.None

private fun pendingRevealAction(
    scroll: Int?,
    stillCurrent: Boolean,
    reply: CompletedReply,
    chronologicalRows: List<ChatListRow>,
    hasOlderMessages: Boolean,
): ReplyRevealScrollAction {
    if (scroll == null || !stillCurrent) return ReplyRevealScrollAction.None
    return decideReplyRevealScrollAction(scroll, reply, chronologicalRows, hasOlderMessages)
}

private suspend fun animateReplyScrollBy(listState: LazyListState, pixels: Float) = coroutineScope {
    launch { listState.animateScrollBy(pixels, tween(durationMillis = 300)) }.join()
}

private suspend fun performReplyRevealScroll(
    action: ReplyRevealScrollAction,
    listState: LazyListState,
    clearSubmittedPlacement: () -> Unit,
) {
    if (action is ReplyRevealScrollAction.ScrollToItem) {
        clearSubmittedPlacement()
        return listState.animateScrollToItem(action.listIndex)
    }
    if (action is ReplyRevealScrollAction.ScrollBy) {
        clearSubmittedPlacement()
        return animateReplyScrollBy(listState, action.pixels)
    }
}

private suspend fun awaitReplyRevealScroll(computeScroll: () -> Int?): Int? =
    snapshotFlow(computeScroll).first { it != null }

suspend fun revealCompletedReply(
    reply: CompletedReply,
    listState: LazyListState,
    chronologicalRows: List<ChatListRow>,
    hasOlderMessages: Boolean,
    computeScroll: () -> Int?,
    isStillCurrentReply: () -> Boolean,
    clearSubmittedPlacement: () -> Unit,
    clearReplyToReveal: () -> Unit,
) {
    var scroll: Int? = null
    runSequentially(
        { scroll = awaitReplyRevealScroll(computeScroll) },
        {
            val action = pendingRevealAction(scroll, isStillCurrentReply(), reply, chronologicalRows, hasOlderMessages)
            performReplyRevealScroll(action, listState, clearSubmittedPlacement)
        },
        { if (isStillCurrentReply()) clearReplyToReveal() },
    )
}
