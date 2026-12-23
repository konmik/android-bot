package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

private fun canTriggerOlderLoad(history: ChatHistoryState, historyAnchor: HistoryViewportAnchor?): Boolean =
    history.hasOlderMessages && !history.loadingHistory && history.historyError == null && historyAnchor == null

private fun firstVisibleIndexForOlderLoad(
    history: ChatHistoryState,
    historyAnchor: HistoryViewportAnchor?,
    listState: LazyListState,
): Int {
    if (!canTriggerOlderLoad(history, historyAnchor)) return Int.MAX_VALUE
    return listState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: Int.MAX_VALUE
}

private fun firstNonLoadingItem(layout: LazyListLayoutInfo): LazyListItemInfo? =
    layout.visibleItemsInfo.firstOrNull { it.key != "history-loading" }

private fun captureHistoryAnchor(
    listState: LazyListState,
    firstLoadedItemKey: String?,
    history: ChatHistoryState,
    requestId: Long,
): HistoryViewportAnchor? {
    val item = firstNonLoadingItem(listState.layoutInfo) ?: return null
    return HistoryViewportAnchor(
        visibleItemKey = item.key.toString(),
        viewportOffset = item.offset,
        firstLoadedItemKey = firstLoadedItemKey,
        previousPageRevision = history.pageRevision,
        previousHistoryError = history.historyError,
        requestId = requestId,
    )
}

private fun isSameAnchor(
    anchor: HistoryViewportAnchor?,
    currentAnchor: HistoryViewportAnchor?,
): Boolean {
    if (anchor == null || currentAnchor == null) return false
    return currentAnchor.requestId == anchor.requestId
}

private fun isAnchorUnchangedAndIdle(
    anchor: HistoryViewportAnchor?,
    currentAnchor: HistoryViewportAnchor?,
    loadingHistory: Boolean,
): Boolean {
    if (loadingHistory) return false
    return isSameAnchor(anchor, currentAnchor)
}

private fun hasSamePageRevision(after: ChatHistoryState, anchor: HistoryViewportAnchor): Boolean =
    after.pageRevision == anchor.previousPageRevision

private fun isHistoryUnchangedSinceAnchor(after: ChatHistoryState, anchor: HistoryViewportAnchor): Boolean {
    if (after.historyError != anchor.previousHistoryError) return false
    return hasSamePageRevision(after, anchor)
}

private fun isUnchangedAnchorAndHistory(
    anchor: HistoryViewportAnchor,
    currentAnchor: HistoryViewportAnchor?,
    after: ChatHistoryState,
): Boolean {
    if (!isAnchorUnchangedAndIdle(anchor, currentAnchor, after.loadingHistory)) return false
    return isHistoryUnchangedSinceAnchor(after, anchor)
}

private fun shouldClearUnchangedAnchor(
    anchor: HistoryViewportAnchor?,
    currentAnchor: HistoryViewportAnchor?,
    after: ChatHistoryState,
): Boolean {
    if (anchor == null) return false
    return isUnchangedAnchorAndHistory(anchor, currentAnchor, after)
}

private fun shouldClearAnchorOnFailure(
    result: Result<Unit, String>,
    anchor: HistoryViewportAnchor?,
    currentAnchor: HistoryViewportAnchor?,
    after: ChatHistoryState,
): Boolean {
    if (result !is Result.Failure) return false
    return shouldClearUnchangedAnchor(anchor, currentAnchor, after)
}

private fun maybeClearAnchorAfterFailure(
    result: Result<Unit, String>,
    anchor: HistoryViewportAnchor?,
    currentAnchor: HistoryViewportAnchor?,
    after: ChatHistoryState,
    clearAnchor: () -> Unit,
) {
    if (shouldClearAnchorOnFailure(result, anchor, currentAnchor, after)) clearAnchor()
}

private fun maybeClearAnchorAfterCancel(
    anchor: HistoryViewportAnchor?,
    currentAnchor: HistoryViewportAnchor?,
    loadingHistory: Boolean,
    clearAnchor: () -> Unit,
) {
    if (isAnchorUnchangedAndIdle(anchor, currentAnchor, loadingHistory)) clearAnchor()
}

private suspend fun awaitNearTopForOlderMessages(
    listState: LazyListState,
    getHistory: () -> ChatHistoryState,
    getAnchor: () -> HistoryViewportAnchor?,
) = coroutineScope {
    snapshotFlow { firstVisibleIndexForOlderLoad(getHistory(), getAnchor(), listState) }.first { it <= 5 }
}

private suspend fun requestOlderMessagesWithAnchor(
    anchor: HistoryViewportAnchor?,
    onRequestOlderMessages: suspend () -> Result<Unit, String>,
    getHistory: () -> ChatHistoryState,
    getAnchor: () -> HistoryViewportAnchor?,
    clearAnchor: () -> Unit,
) = coroutineScope {
    try {
        val result = onRequestOlderMessages()
        maybeClearAnchorAfterFailure(result, anchor, getAnchor(), getHistory(), clearAnchor)
    } catch (cancelled: CancellationException) {
        maybeClearAnchorAfterCancel(anchor, getAnchor(), getHistory().loadingHistory, clearAnchor)
        throw cancelled
    }
}

private suspend fun awaitAnchorSettled(
    anchor: HistoryViewportAnchor?,
    getAnchor: () -> HistoryViewportAnchor?,
) = coroutineScope {
    if (anchor != null) snapshotFlow { getAnchor()?.requestId != anchor.requestId }.first { it }
}

suspend fun loadOlderMessagesOnce(
    listState: LazyListState,
    onRequestOlderMessages: suspend () -> Result<Unit, String>,
    getHistory: () -> ChatHistoryState,
    getFirstLoadedItemKey: () -> String?,
    nextRequestId: () -> Long,
    getAnchor: () -> HistoryViewportAnchor?,
    setAnchor: (HistoryViewportAnchor?) -> Unit,
) {
    var anchor: HistoryViewportAnchor? = null
    runSequentially(
        { awaitNearTopForOlderMessages(listState, getHistory, getAnchor) },
        {
            anchor = captureHistoryAnchor(listState, getFirstLoadedItemKey(), getHistory(), nextRequestId())
            setAnchor(anchor)
            requestOlderMessagesWithAnchor(anchor, onRequestOlderMessages, getHistory, getAnchor) { setAnchor(null) }
        },
        { awaitAnchorSettled(anchor, getAnchor) },
    )
}

private fun submissionTargetTop(target: SubmittedTurnPlacement, measuredMiddleOffset: Int): Int =
    if (target.isFirstTurn) 0 else measuredMiddleOffset - (target.bubbleHeight ?: 0)

private fun isLayoutReadyForSubmission(layout: LazyListLayoutInfo, listIndex: Int): Boolean =
    !layout.reverseLayout && layout.totalItemsCount > listIndex

private fun removableExtraTopPadding(layout: LazyListLayoutInfo, extraTopPaddingPx: Int): Int {
    val firstItem = layout.visibleItemsInfo.firstOrNull { it.index == 0 } ?: return extraTopPaddingPx
    return extraTopPaddingPx.coerceAtMost((-firstItem.offset).coerceAtLeast(0))
}

private suspend fun awaitSubmissionLayout(listState: LazyListState, listIndex: Int) = coroutineScope {
    snapshotFlow { listState.layoutInfo }.first { isLayoutReadyForSubmission(it, listIndex) }
}

private suspend fun expandExtraTopPaddingIfNeeded(
    listState: LazyListState,
    targetTop: Int,
    getExtraTopPadding: () -> Int,
    setExtraTopPadding: (Int) -> Unit,
) = coroutineScope {
    val extraTop = getExtraTopPadding()
    val addedSpace = (targetTop - extraTop).coerceAtLeast(0)
    if (addedSpace > 0) {
        setExtraTopPadding(extraTop + addedSpace)
        listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset + addedSpace)
        withFrameNanos { }
    }
}

private suspend fun shrinkExtraTopPaddingIfNeeded(
    listState: LazyListState,
    targetIndex: Int,
    targetTop: Int,
    getExtraTopPadding: () -> Int,
    setExtraTopPadding: (Int) -> Unit,
) = coroutineScope {
    val extraTop = getExtraTopPadding()
    val removableSpace = removableExtraTopPadding(listState.layoutInfo, extraTop)
    if (removableSpace > 0) {
        val nextExtraTop = extraTop - removableSpace
        setExtraTopPadding(nextExtraTop)
        listState.requestScrollToItem(targetIndex, nextExtraTop - targetTop)
        withFrameNanos { }
    }
}

suspend fun animateToSubmittedTurn(
    listState: LazyListState,
    target: SubmittedTurnPlacement,
    measuredMiddleOffset: Int,
    getExtraTopPadding: () -> Int,
    setExtraTopPadding: (Int) -> Unit,
    onSettled: (Pair<SubmittedTurnPlacement, Int>?) -> Unit,
) {
    onSettled(null)
    val targetTop = submissionTargetTop(target, measuredMiddleOffset)
    runSequentially(
        { awaitSubmissionLayout(listState, target.listIndex) },
        { expandExtraTopPaddingIfNeeded(listState, targetTop, getExtraTopPadding, setExtraTopPadding) },
        { listState.animateScrollToItem(target.listIndex, getExtraTopPadding() - targetTop) },
        { shrinkExtraTopPaddingIfNeeded(listState, target.listIndex, targetTop, getExtraTopPadding, setExtraTopPadding) },
        { onSettled(target to measuredMiddleOffset) },
    )
}

private fun shouldRestoreHistoryAnchor(
    anchor: HistoryViewportAnchor,
    firstLoadedItemKey: String?,
    hasOlderMessages: Boolean,
): Boolean = anchor.firstLoadedItemKey != firstLoadedItemKey || !hasOlderMessages

private fun hasNewHistoryError(history: ChatHistoryState, anchor: HistoryViewportAnchor): Boolean =
    history.historyError != null && history.historyError != anchor.previousHistoryError

private fun shouldDismissHistoryAnchor(history: ChatHistoryState, anchor: HistoryViewportAnchor): Boolean =
    hasNewHistoryError(history, anchor) || history.pageRevision != anchor.previousPageRevision

private fun restoreHistoryAnchorAction(
    anchor: HistoryViewportAnchor,
    hasOlderMessages: Boolean,
    chronologicalRows: List<ChatListRow>,
): HistoryAnchorAction {
    val index = indexOfRowKey(chronologicalRows, anchor.visibleItemKey)
    if (index < 0) return HistoryAnchorAction.Clear
    return HistoryAnchorAction.ScrollAndClear(listIndexWithOlderHeader(index, hasOlderMessages), -anchor.viewportOffset)
}

fun decideHistoryAnchorAction(
    anchor: HistoryViewportAnchor?,
    history: ChatHistoryState,
    firstLoadedItemKey: String?,
    chronologicalRows: List<ChatListRow>,
): HistoryAnchorAction {
    if (anchor == null || history.loadingHistory) return HistoryAnchorAction.Keep
    if (shouldRestoreHistoryAnchor(anchor, firstLoadedItemKey, history.hasOlderMessages)) {
        return restoreHistoryAnchorAction(anchor, history.hasOlderMessages, chronologicalRows)
    }
    return if (shouldDismissHistoryAnchor(history, anchor)) HistoryAnchorAction.Clear else HistoryAnchorAction.Keep
}

suspend fun applyHistoryAnchorAction(
    action: HistoryAnchorAction,
    listState: LazyListState,
    expectedItemCount: Int,
    clearAnchor: () -> Unit,
) {
    if (action is HistoryAnchorAction.ScrollAndClear) {
        return runSequentially(
            { snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it == expectedItemCount } },
            { listState.scrollToItem(action.listIndex, action.offset) },
            { clearAnchor() },
        )
    }
    if (action is HistoryAnchorAction.Clear) clearAnchor()
}
