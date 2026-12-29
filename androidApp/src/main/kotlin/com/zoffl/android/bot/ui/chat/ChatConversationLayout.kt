package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.node.Ref
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.rememberMarkdownState
import com.zoffl.android.bot.R
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.android.bot.ui.components.LoadingPill
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
private fun rememberNewestMarkdownState(
    cwd: String,
    newestRowKey: String?,
    newestAssistant: ChatTimelineRow.Message?,
): State? {
    val newestMarkdown = key(cwd, newestRowKey) {
        newestAssistant?.let { rememberMarkdownState(it.text, retainState = true, immediate = true) }
    }
    return newestMarkdown?.state?.collectAsState()?.value
}

@Composable
fun ChatConversationLayout(
    history: ChatHistoryState,
    awaitingSubmittedTurn: Boolean,
    hasError: Boolean,
    onSubmittedTurnShown: () -> Unit,
    onRequestOlderMessages: suspend () -> Result<Unit, String>,
    topBar: @Composable () -> Unit,
    composerContent: @Composable () -> Unit,
    cwd: String = OPEN_CHAT_CWD,
) {
    val previousBottomClearanceRef = remember(cwd) { Ref<Dp>() }
    val nextHistoryAnchorIdRef = remember(cwd) { Ref<Long>().apply { value = 0L } }
    fun nextHistoryAnchorId(): Long {
        val next = (nextHistoryAnchorIdRef.value ?: 0L) + 1L
        nextHistoryAnchorIdRef.value = next
        return next
    }
    val turns = chatTurnsOf(history.content)
    val parsedInstructions = rememberParsedMarkdown((history.content as? ChatContentState.Empty.Bot)?.instructions)
    val chronologicalRows = remember(turns) { buildChronologicalRows(turns) }
    val latestHistory by rememberUpdatedState(history)
    val latestRows by rememberUpdatedState(chronologicalRows)
    val newestRowKey = lastRowKey(chronologicalRows)
    val firstLoadedItemKey = firstRowKey(chronologicalRows)
    var previousNewestRowKey by remember(cwd) { mutableStateOf(newestRowKey) }
    val newestUserTurnKey = remember(turns) { findNewestUserTurnKey(turns) }
    var previousUserTurnKey by remember(cwd) { mutableStateOf(newestUserTurnKey) }
    var reserveLatestTurn by remember(cwd) { mutableStateOf(false) }
    var submittedPlacement by remember(cwd) { mutableStateOf<SubmittedTurnPlacement?>(null) }
    val hasNewSubmittedTurn = detectNewSubmittedTurn(
        chronologicalRows,
        previousNewestRowKey,
        newestUserTurnKey,
        previousUserTurnKey,
        awaitingSubmittedTurn,
    )
    val reservedTurnKey = resolveReservedTurnKey(newestUserTurnKey, hasNewSubmittedTurn, reserveLatestTurn)
    val reservedTurnRows = remember(turns, reservedTurnKey) {
        findReservedTurnRows(turns, reservedTurnKey)
    }
    val reservedRowKeys = remember(reservedTurnRows) { timelineRowKeySet(reservedTurnRows) }
    var positioningInitialHistory by remember(cwd) { mutableStateOf(true) }
    var extraTopPaddingPx by remember(cwd) { mutableStateOf(0) }
    var initialLayoutSettled by remember(cwd) { mutableStateOf(false) }
    val useReverseHistoryLayout = shouldUseReverseHistoryLayout(positioningInitialHistory, hasNewSubmittedTurn)
    val density = LocalDensity.current
    val displayedRows = remember(chronologicalRows, useReverseHistoryLayout) {
        orderDisplayedRows(chronologicalRows, useReverseHistoryLayout)
    }
    val bodyStage = resolveChatBodyStage(history.content, parsedInstructions != null)
    var activeHistoryListState by remember(cwd) { mutableStateOf(LazyListState()) }
    val historyListState = activeHistoryListState
    val lastRowListIndex = listIndexWithOlderHeader(chronologicalRows.lastIndex, history.hasOlderMessages)
    var settledSubmission by remember(historyListState) { mutableStateOf<Pair<SubmittedTurnPlacement, Int>?>(null) }
    val scrollStateRef = remember(cwd) { Ref<ChatScrollState>().apply { value = ChatScrollState() } }
    var historyAnchor by remember(cwd) { mutableStateOf<HistoryViewportAnchor?>(null) }
    val completedMessageId = completedMessageIdOf(history)
    val completionId = completedDurableIdOf(history)
    val newestIsCompletedReply = isNewestCompletedReply(completedMessageId, chronologicalRows)
    var observedCompletionId by remember(cwd) { mutableStateOf(completionId) }
    val latestTurn = turns.lastOrNull()
    val latestTurnRowKeys = remember(latestTurn) { turnRowKeySet(latestTurn) }
    val completedReply = remember(completedMessageId, latestTurn) { findCompletedReply(completedMessageId, latestTurn) }
    var replyToReveal by remember(cwd) { mutableStateOf<CompletedReply?>(null) }
    val pendingReply = replyToReveal
    val revealRowKeys = remember(pendingReply) { replyRowKeySet(pendingReply) }
    val settledReplyRows = remember(cwd, pendingReply) { mutableStateMapOf<String, String>() }
    val parsedMessages = remember(cwd) { mutableMapOf<String, State.Success>() }
    val measuredMessages = remember(cwd) { mutableStateMapOf<String, Pair<String, Int>>() }
    val reservedRowHeights = remember(cwd) { mutableStateMapOf<String, Int>() }
    fun recordReservedRowHeight(key: String, heightPx: Int) {
        if (reservedRowHeights[key] != heightPx) reservedRowHeights[key] = heightPx
    }
    fun updateSubmissionBubbleHeight(itemKey: String, height: Int) {
        val updated = updateSubmittedBubbleHeight(submittedPlacement, itemKey, height)
        if (updated != submittedPlacement) submittedPlacement = updated
    }
    val newestAssistant = findNewestAssistantMessage(chronologicalRows)
    val newestMarkdownState = rememberNewestMarkdownState(cwd, newestRowKey, newestAssistant)
    var rowKeyAwaitingScroll by remember(cwd) { mutableStateOf<String?>(null) }
    val initialReverseLayout = currentInitialReverseLayout(useReverseHistoryLayout, historyListState)
    val initialRowMeasurementsReady = areInitialRowMeasurementsReady(initialReverseLayout, displayedRows, measuredMessages)
    LaunchedEffect(useReverseHistoryLayout, layoutViewportSize(initialReverseLayout), initialRowMeasurementsReady) {
        initialLayoutSettled = false
        if (isInitialLayoutReadyToSettle(useReverseHistoryLayout, initialRowMeasurementsReady)) {
            awaitFrames(2)
            initialLayoutSettled = true
        }
    }
    LaunchedEffect(cwd, chronologicalRows) {
        pruneRowCaches(chronologicalRows, parsedMessages, measuredMessages, reservedRowHeights)
        val pending = pendingAssistantMarkdown(chronologicalRows, parsedMessages)
        if (pending.isNotEmpty()) {
            parsePendingAssistantMessages(pending, { latestRows }, parsedMessages)
        }
    }
    val viewportHeight = remember(historyListState) {
        derivedStateOf { usableViewportHeight(historyListState.layoutInfo) }
    }.value
    LaunchedEffect(historyListState, useReverseHistoryLayout, lastRowListIndex) {
        snapshotFlow { captureScrollSnapshot(historyListState, lastRowListIndex) }
            .distinctUntilChanged()
            .collect { [currentViewportHeight, atTail, atRestAtBottom] ->
                scrollStateRef.value = applyScrollSnapshot(
                    current = currentScrollState(scrollStateRef),
                    currentViewportHeight = currentViewportHeight,
                    atTail = atTail,
                    atRestAtBottom = atRestAtBottom,
                )
            }
    }
    LaunchedEffect(historyListState, useReverseHistoryLayout, history.loadingHistory, firstLoadedItemKey, history.pageRevision, history.historyError) {
        if (shouldTrackHistoryAnchor(useReverseHistoryLayout, history.loadingHistory)) {
            snapshotFlow {
                historyListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "history-loading" }
                    ?.let { it.key.toString() to it.offset }
            }.distinctUntilChanged().collect { visible ->
                val anchor = historyAnchor
                val requestId = anchor?.requestId ?: nextHistoryAnchorId()
                historyAnchor = nextHistoryAnchor(anchor, visible, firstLoadedItemKey, history, requestId)
            }
        }
    }
    val newestAssistantMessageMeasured = isNewestAssistantMeasured(newestAssistant, newestRowKey, measuredMessages)
    val switchFromInitialLayout = shouldSwitchFromInitialLayout(initialLayoutSettled, initialRowMeasurementsReady)
    fun applyInitialTransition(transition: InitialLayoutTransition?) {
        if (transition == null) return
        extraTopPaddingPx = transition.extraTopPaddingPx
        activeHistoryListState = LazyListState(
            firstVisibleItemIndex = transition.firstVisibleItemIndex,
            firstVisibleItemScrollOffset = transition.firstVisibleItemScrollOffset,
        )
        positioningInitialHistory = false
    }
    fun applySideEffectState(
        revealSync: RevealSyncResult,
        newSubmittedPlacement: SubmittedTurnPlacement?,
        scrollRequest: Pair<Int, Int>?,
        canScrollToNewestRow: Boolean,
        nextAwaitingScroll: String?,
    ) {
        replyToReveal = revealSync.replyToReveal
        observedCompletionId = completionId
        submittedPlacement = newSubmittedPlacement
        if (hasNewSubmittedTurn) {
            onSubmittedTurnShown()
            reserveLatestTurn = true
            positioningInitialHistory = false
        }
        if (scrollRequest != null) {
            historyListState.requestScrollToItem(scrollRequest.first, scrollRequest.second)
        }
        rowKeyAwaitingScroll = if (canScrollToNewestRow || hasNewSubmittedTurn) null else nextAwaitingScroll
        previousNewestRowKey = newestRowKey
        previousUserTurnKey = newestUserTurnKey
    }
    SideEffect {
        applyInitialTransition(computeInitialLayoutTransition(switchFromInitialLayout, initialReverseLayout))
        cacheNewestMarkdown(newestRowKey, newestMarkdownState, newestAssistant, parsedMessages)
        val currentScroll = currentScrollState(scrollStateRef)
        val layout = historyListState.layoutInfo
        val stickToBottomNow = isStickingToBottom(useReverseHistoryLayout, historyListState.canScrollForward)
        val nextFollowing = computeNextFollowing(hasNewSubmittedTurn, stickToBottomNow, historyListState.isScrollInProgress, currentScroll.followingReplies)
        val revealSync = syncReplyReveal(replyToReveal, completedReply, completionId, observedCompletionId, useReverseHistoryLayout)
        val awaitingAfterSync = resolveAwaitingScrollAfterSync(rowKeyAwaitingScroll, revealSync.clearRowKeyAwaitingScroll)
        val nextAwaitingScroll = computeAwaitingScrollKey(
            current = awaitingAfterSync,
            replyToReveal = revealSync.replyToReveal,
            newestIsCompletedReply = newestIsCompletedReply,
            useReverseHistoryLayout = useReverseHistoryLayout,
            reservedTurnKey = reservedTurnKey,
            newestRowKey = newestRowKey,
            previousNewestRowKey = previousNewestRowKey,
            stickToBottomNow = stickToBottomNow,
            history = history,
            chronologicalRows = chronologicalRows,
        )
        val canScrollToNewestRow = canScrollToAwaitingRow(newestAssistantMessageMeasured, nextAwaitingScroll, newestRowKey)
        val resizedAtBottom = isResizedAtBottom(useReverseHistoryLayout, reservedTurnKey, currentScroll, viewportHeight)
        val nextPlacement = nextSubmittedPlacement(newestUserTurnKey, hasNewSubmittedTurn, submittedPlacement, chronologicalRows, history.hasOlderMessages)
        val scrollRequest = computeScrollRequest(
            submittedPlacement = nextPlacement,
            replyToReveal = revealSync.replyToReveal,
            canScrollToNewestRow = canScrollToNewestRow,
            resizedAtBottom = resizedAtBottom,
            lastRowListIndex = lastRowListIndex,
            tailSize = tailItemSize(layout, newestRowKey),
            layout = layout,
        )
        applySideEffectState(revealSync, nextPlacement, scrollRequest, canScrollToNewestRow, nextAwaitingScroll)
        val previouslyAtTail = computePreviouslyAtTail(
            useReverseHistoryLayout = useReverseHistoryLayout,
            canScrollBackward = historyListState.canScrollBackward,
            stickToBottomNow = stickToBottomNow,
            tailInViewNow = isTailItemInView(layout, lastRowListIndex),
            resizedAtBottom = resizedAtBottom,
            scrollRequest = scrollRequest,
        )
        scrollStateRef.value = computeNextScrollState(currentScroll, viewportHeight, previouslyAtTail, nextFollowing)
    }
    LaunchedEffect(historyListState) {
        historyListState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                submittedPlacement = null
                val current = currentScrollState(scrollStateRef)
                scrollStateRef.value = current.copy(followingReplies = false)
            }
        }
    }
    LaunchedEffect(cwd, historyListState, useReverseHistoryLayout) {
        while (!useReverseHistoryLayout) {
            loadOlderMessagesOnce(
                listState = historyListState,
                onRequestOlderMessages = onRequestOlderMessages,
                getHistory = { latestHistory },
                getFirstLoadedItemKey = { latestRows.firstOrNull()?.item?.key },
                nextRequestId = ::nextHistoryAnchorId,
                getAnchor = { historyAnchor },
                setAnchor = { historyAnchor = it },
            )
        }
    }
    Scaffold(
        modifier = Modifier.background(MaterialTheme.colorScheme.background)
            .imePadding()
            .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Horizontal)),
        topBar = topBar,
        bottomBar = composerContent,
    ) { barPadding ->
        BoxWithConstraints(
            Modifier.fillMaxSize().onPlaced {
                val measuredBottom = barPadding.calculateBottomPadding() + 16.dp
                if (!shouldPreserveComposerClearance(awaitingSubmittedTurn, hasNewSubmittedTurn, hasError)) {
                    previousBottomClearanceRef.value = measuredBottom
                }
            },
        ) {
            val metrics = computeChatViewportMetrics(
                maxHeight = maxHeight,
                barPadding = barPadding,
                density = density,
                previousBottomClearance = previousBottomClearanceRef.value,
                awaitingSubmittedTurn = awaitingSubmittedTurn,
                hasNewSubmittedTurn = hasNewSubmittedTurn,
                hasError = hasError,
                submittedPlacement = submittedPlacement,
                reservedTurnKey = reservedTurnKey,
                reservedTurnRows = reservedTurnRows,
                reservedRowHeights = reservedRowHeights,
                history = history,
                useReverseHistoryLayout = useReverseHistoryLayout,
                chronologicalRowCount = chronologicalRows.size,
            )
            LaunchedEffect(cwd, historyListState, submittedPlacement, metrics.measuredMiddleOffset) {
                val target = submittedPlacement ?: return@LaunchedEffect
                animateToSubmittedTurn(
                    listState = historyListState,
                    target = target,
                    measuredMiddleOffset = metrics.measuredMiddleOffset,
                    getExtraTopPadding = { extraTopPaddingPx },
                    setExtraTopPadding = { extraTopPaddingPx = it },
                    onSettled = { settledSubmission = it },
                )
            }
            LaunchedEffect(historyListState, firstLoadedItemKey, chronologicalRows.size, history.hasOlderMessages,
                history.loadingHistory, history.pageRevision, history.historyError, historyAnchor, metrics.showReservedSpacer) {
                reconcileHistoryAnchor(
                    anchor = historyAnchor,
                    history = history,
                    firstLoadedItemKey = firstLoadedItemKey,
                    chronologicalRows = chronologicalRows,
                    listState = historyListState,
                    expectedItemCount = metrics.expectedItemCount,
                    clearAnchor = { historyAnchor = null },
                )
            }
            LaunchedEffect(historyListState, pendingReply, metrics.topClearance, metrics.measuredBottomClearance, metrics.expectedItemCount, history.loadingHistory) {
                val reply = activeReplyToReveal(pendingReply, history.loadingHistory) ?: return@LaunchedEffect
                val topClearancePx = with(density) { metrics.topClearance.roundToPx() }
                val bottomClearancePx = with(density) { metrics.measuredBottomClearance.roundToPx() }
                revealCompletedReply(
                    reply = reply,
                    listState = historyListState,
                    chronologicalRows = chronologicalRows,
                    hasOlderMessages = history.hasOlderMessages,
                    computeScroll = {
                        computeReplyRevealScroll(
                            reply = reply,
                            historyAnchor = historyAnchor,
                            listState = historyListState,
                            submission = submittedPlacement,
                            settledSubmission = settledSubmission,
                            measuredMiddleOffset = metrics.measuredMiddleOffset,
                            expectedItemCount = metrics.expectedItemCount,
                            scrollStateRef = scrollStateRef,
                            revealRowKeys = revealRowKeys,
                            latestTurnRowKeys = latestTurnRowKeys,
                            settledReplyRows = settledReplyRows,
                            topClearancePx = topClearancePx,
                            bottomClearancePx = bottomClearancePx,
                        )
                    },
                    isStillCurrentReply = { replyToReveal == reply },
                    clearSubmittedPlacement = { submittedPlacement = null },
                    clearReplyToReveal = { replyToReveal = null },
                )
            }
            ChatHistoryList(
                cwd = cwd,
                history = history,
                bodyStage = bodyStage,
                parsedInstructions = parsedInstructions,
                displayedRows = displayedRows,
                historyListState = historyListState,
                useReverseHistoryLayout = useReverseHistoryLayout,
                barPadding = barPadding,
                topClearance = metrics.topClearance,
                bottomClearance = metrics.bottomClearance,
                extraHistoryTopPadding = with(density) { extraTopPaddingPx.toDp() },
                preserveComposerClearance = metrics.preserveComposerClearance,
                reservedRowKeys = reservedRowKeys,
                submittedPlacement = submittedPlacement,
                newestRowKey = newestRowKey,
                revealRowKeys = revealRowKeys,
                parsedMessages = parsedMessages,
                newestMarkdownState = newestMarkdownState,
                measuredMessages = measuredMessages,
                settledReplyRows = settledReplyRows,
                showReservedSpacer = metrics.showReservedSpacer,
                reservedSpacerHeight = metrics.reservedSpacerHeight,
                onRecordReservedRowHeight = ::recordReservedRowHeight,
                onUpdateSubmissionBubbleHeight = ::updateSubmissionBubbleHeight,
            )
            LoadingPill(
                shouldShowChatLoadingPill(history.content, bodyStage),
                label = stringResource(R.string.chat_opening),
                containerColor = MaterialTheme.colorScheme.background,
                testTag = "loading-layer",
                modifier = Modifier.align(Alignment.TopCenter).padding(top = metrics.topClearance + 8.dp),
            )
        }
    }
}

private fun nextHistoryAnchor(
    current: HistoryViewportAnchor?,
    visible: Pair<String, Int>?,
    firstLoadedItemKey: String?,
    history: ChatHistoryState,
    newRequestId: Long,
): HistoryViewportAnchor? {
    if (visible == null) return current
    if (current != null) return updateExistingHistoryAnchor(current, visible, firstLoadedItemKey)
    return HistoryViewportAnchor(
        visible.first,
        visible.second,
        firstLoadedItemKey,
        history.pageRevision,
        history.historyError,
        newRequestId,
    )
}

private fun updateExistingHistoryAnchor(
    current: HistoryViewportAnchor,
    visible: Pair<String, Int>,
    firstLoadedItemKey: String?,
): HistoryViewportAnchor =
    if (current.firstLoadedItemKey == firstLoadedItemKey) {
        current.copy(visibleItemKey = visible.first, viewportOffset = visible.second)
    } else {
        current
    }
