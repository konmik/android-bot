package com.zoffl.mybot.ui.chat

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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.model.State
import com.mikepenz.markdown.model.rememberMarkdownState
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.ui.components.LoadingPill
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
fun ChatConversationLayout(
    history: ChatHistoryState,
    awaitingSubmittedTurn: Boolean,
    hasError: Boolean,
    onSubmittedTurnShown: () -> Unit,
    onRequestOlderMessages: suspend () -> Result<Unit, String>,
    topBar: @Composable () -> Unit,
    composerContent: @Composable () -> Unit,
    opening: Boolean = false,
) {
    val cwd = history.cwd
    val previousBottomClearanceRef = remember(cwd) { Ref<Dp>().apply { value = 0.dp } }
    val chronologicalRows = remember(history.timeline.turns) {
        history.timeline.turns.flatMap { turn ->
            val lastIndex = turn.rows.lastIndex
            turn.rows.mapIndexed { index, item ->
                ChatListRow(item, turn.key, index == lastIndex)
            }
        }
    }
    val latestHistory by rememberUpdatedState(history)
    val latestRows by rememberUpdatedState(chronologicalRows)
    val newestRowKey = chronologicalRows.lastOrNull()?.item?.key
    val firstLoadedItemKey = chronologicalRows.firstOrNull()?.item?.key
    var previousNewestRowKey by remember(cwd) { mutableStateOf(newestRowKey) }
    val newestUserTurnKey = remember(history.timeline.turns) {
        history.timeline.turns.lastOrNull { turn ->
            when (val row = turn.rows.first().row) {
                is ChatTimelineRow.Message -> row.role == ChatRole.User
                is ChatTimelineRow.Image -> row.role == ChatRole.User
                else -> false
            }
        }?.key
    }
    var previousUserTurnKey by remember(cwd) { mutableStateOf(newestUserTurnKey) }
    var reserveLatestTurn by remember(cwd) { mutableStateOf(false) }
    var submittedPlacement by remember(cwd) { mutableStateOf<SubmittedTurnPlacement?>(null) }
    val previousTailRowIndex = chronologicalRows.indexOfFirst { it.item.key == previousNewestRowKey }
    val newUserRowIndex = chronologicalRows.indexOfFirst { it.item.key == newestUserTurnKey }
    val hasNewSubmittedTurn = newestUserTurnKey != null && newestUserTurnKey != previousUserTurnKey &&
        (awaitingSubmittedTurn || previousTailRowIndex in 0..<newUserRowIndex)
    val reservedTurnKey = newestUserTurnKey.takeIf { hasNewSubmittedTurn || reserveLatestTurn }
    val reservedTurnRows = remember(history.timeline.turns, reservedTurnKey) {
        reservedTurnKey?.let { key -> history.timeline.turns.lastOrNull { it.key == key }?.rows }.orEmpty()
    }
    val reservedRowKeys = remember(reservedTurnRows) { reservedTurnRows.mapTo(hashSetOf()) { it.key } }
    var positioningInitialHistory by remember(cwd) { mutableStateOf(true) }
    var extraTopPaddingPx by remember(cwd) { mutableStateOf(0) }
    var initialLayoutSettled by remember(cwd) { mutableStateOf(false) }
    val useReverseHistoryLayout = positioningInitialHistory && !hasNewSubmittedTurn
    val density = LocalDensity.current
    val displayedRows = remember(chronologicalRows, useReverseHistoryLayout) {
        if (useReverseHistoryLayout) chronologicalRows.asReversed() else chronologicalRows
    }
    var activeHistoryListState by remember(cwd) { mutableStateOf(LazyListState()) }
    val historyListState = activeHistoryListState
    val lastRowListIndex = chronologicalRows.lastIndex + if (history.hasOlderMessages) 1 else 0
    var settledSubmission by remember(historyListState) { mutableStateOf<Pair<SubmittedTurnPlacement, Int>?>(null) }
    val scrollStateRef = remember(cwd) { Ref<ChatScrollState>().apply { value = ChatScrollState() } }
    var historyAnchor by remember(cwd) { mutableStateOf<HistoryViewportAnchor?>(null) }
    val completion = history.completedAssistantMessage
    val completedMessageId = completion?.messageId
    val completionId = completion?.durableId
    val newestIsCompletedReply = completedMessageId != null &&
        chronologicalRows.lastOrNull()?.item?.let(::chatMessageKey) == "message:$completedMessageId"
    var observedCompletionId by remember(cwd) { mutableStateOf(completionId) }
    val latestTurn = history.timeline.turns.lastOrNull()
    val latestTurnRowKeys = remember(latestTurn) { latestTurn?.rows?.mapTo(hashSetOf()) { it.key }.orEmpty() }
    val completedReply = remember(completedMessageId, latestTurn) {
        if (completedMessageId == null || latestTurn == null) return@remember null
        val rows = latestTurn.rows.filter { item ->
            chatMessageKey(item) == "message:$completedMessageId" && when (val row = item.row) {
                is ChatTimelineRow.Message -> row.role == ChatRole.Assistant
                is ChatTimelineRow.Image -> row.role == ChatRole.Assistant
                is ChatTimelineRow.Tools -> false
            }
        }
        CompletedReply(latestTurn.key, rows).takeIf { rows.isNotEmpty() }
    }
    var replyToReveal by remember(cwd) { mutableStateOf<CompletedReply?>(null) }
    val pendingReply = replyToReveal
    val revealRowKeys = remember(pendingReply) { pendingReply?.rows?.mapTo(hashSetOf()) { it.key }.orEmpty() }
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
    val newestAssistant = (chronologicalRows.lastOrNull()?.item?.row as? ChatTimelineRow.Message)
        ?.takeIf { it.role == ChatRole.Assistant }
    val newestMarkdown = key(cwd, newestRowKey) {
        newestAssistant?.let { rememberMarkdownState(it.text, retainState = true, immediate = true) }
    }
    val newestMarkdownState = newestMarkdown?.state?.collectAsState()?.value
    var rowKeyAwaitingScroll by remember(cwd) { mutableStateOf<String?>(null) }
    val initialReverseLayout = if (useReverseHistoryLayout) historyListState.layoutInfo else null
    val initialRowMeasurementsReady = initialReverseLayout != null && initialReverseLayout.visibleItemsInfo.isNotEmpty() &&
        initialReverseLayout.visibleItemsInfo.all { visible ->
            val item = displayedRows.getOrNull(visible.index)?.item
            val row = item?.row as? ChatTimelineRow.Message
            row?.role != ChatRole.Assistant || measuredMessages[item.key]?.first == row.text
        }
    LaunchedEffect(useReverseHistoryLayout, initialReverseLayout?.viewportSize, initialRowMeasurementsReady) {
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
            .collect { (currentViewportHeight, atTail, atRestAtBottom) ->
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
                if (visible != null && (anchor == null || anchor.firstLoadedItemKey == firstLoadedItemKey)) {
                    historyAnchor = HistoryViewportAnchor(
                        visible.first,
                        visible.second,
                        firstLoadedItemKey,
                        history.pageRevision,
                        history.historyError,
                    )
                }
            }
        }
    }
    val newestAssistantMessageMeasured = newestAssistant == null ||
        measuredMessages[newestRowKey]?.first == newestAssistant.text
    val switchFromInitialLayout = initialLayoutSettled && initialRowMeasurementsReady
    fun applyInitialTransition(transition: InitialLayoutTransition?) {
        if (transition == null) return
        extraTopPaddingPx = transition.extraTopPaddingPx
        activeHistoryListState = transition.listState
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
                if (!(awaitingSubmittedTurn && !hasNewSubmittedTurn && !hasError)) {
                    previousBottomClearanceRef.value = measuredBottom
                }
            },
        ) {
            val topClearance = barPadding.calculateTopPadding() + 16.dp
            val measuredBottomClearance = barPadding.calculateBottomPadding() + 16.dp
            val preserveComposerClearance = awaitingSubmittedTurn && !hasNewSubmittedTurn && !hasError
            val bottomClearance = if (preserveComposerClearance) previousBottomClearanceRef.value ?: measuredBottomClearance else measuredBottomClearance
            val turnMinimumHeight = (maxHeight - topClearance - bottomClearance).coerceAtLeast(0.dp)
            val measuredMiddleOffset = with(density) { (turnMinimumHeight / 2).roundToPx() }
            val reservedBubbleHeight = submittedPlacement?.bubbleHeight ?: reservedTurnKey?.let { reservedRowHeights[it] } ?: 0
            val firstTurnReserved = reservedTurnKey == history.timeline.turns.firstOrNull()?.key && !history.hasOlderMessages
            val reservedTurnMinimumHeight = turnMinimumHeight + with(density) {
                if (firstTurnReserved) 0.dp else (reservedBubbleHeight - measuredMiddleOffset).coerceAtLeast(0).toDp()
            }
            val reservedSpacerHeight = if (reservedTurnKey != null && !useReverseHistoryLayout) {
                val reservedRowsHeightPx = reservedTurnRows.sumOf { reservedRowHeights[it.key] ?: 0 } +
                    (reservedTurnRows.size - 1).coerceAtLeast(0) * with(density) { 20.dp.roundToPx() }
                val remainingPx = with(density) { reservedTurnMinimumHeight.roundToPx() } -
                    reservedRowsHeightPx - with(density) { 16.dp.roundToPx() }
                with(density) { remainingPx.coerceAtLeast(0).toDp() }
            } else 0.dp
            val showReservedSpacer = reservedSpacerHeight > 0.dp
            val expectedItemCount = chronologicalRows.size +
                (if (history.hasOlderMessages) 1 else 0) +
                (if (showReservedSpacer) 1 else 0)
            LaunchedEffect(cwd, historyListState, submittedPlacement, measuredMiddleOffset) {
                val target = submittedPlacement ?: return@LaunchedEffect
                animateToSubmittedTurn(
                    listState = historyListState,
                    target = target,
                    measuredMiddleOffset = measuredMiddleOffset,
                    getExtraTopPadding = { extraTopPaddingPx },
                    setExtraTopPadding = { extraTopPaddingPx = it },
                    onSettled = { settledSubmission = it },
                )
            }
            LaunchedEffect(historyListState, firstLoadedItemKey, chronologicalRows.size, history.hasOlderMessages,
                history.loadingHistory, history.pageRevision, history.historyError, historyAnchor, showReservedSpacer) {
                val action = decideHistoryAnchorAction(historyAnchor, history, firstLoadedItemKey, chronologicalRows)
                applyHistoryAnchorAction(action, historyListState, expectedItemCount) { historyAnchor = null }
            }
            LaunchedEffect(historyListState, pendingReply, topClearance, measuredBottomClearance, expectedItemCount, history.loadingHistory) {
                val reply = activeReplyToReveal(pendingReply, history.loadingHistory) ?: return@LaunchedEffect
                val topClearancePx = with(density) { topClearance.roundToPx() }
                val bottomClearancePx = with(density) { measuredBottomClearance.roundToPx() }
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
                            measuredMiddleOffset = measuredMiddleOffset,
                            expectedItemCount = expectedItemCount,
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
                history = history,
                opening = opening,
                displayedRows = displayedRows,
                historyListState = historyListState,
                useReverseHistoryLayout = useReverseHistoryLayout,
                barPadding = barPadding,
                topClearance = topClearance,
                bottomClearance = bottomClearance,
                extraHistoryTopPadding = with(density) { extraTopPaddingPx.toDp() },
                preserveComposerClearance = preserveComposerClearance,
                reservedRowKeys = reservedRowKeys,
                submittedPlacement = submittedPlacement,
                newestRowKey = newestRowKey,
                revealRowKeys = revealRowKeys,
                parsedMessages = parsedMessages,
                newestMarkdownState = newestMarkdownState,
                measuredMessages = measuredMessages,
                settledReplyRows = settledReplyRows,
                showReservedSpacer = showReservedSpacer,
                reservedSpacerHeight = reservedSpacerHeight,
                onRecordReservedRowHeight = ::recordReservedRowHeight,
                onUpdateSubmissionBubbleHeight = ::updateSubmissionBubbleHeight,
            )
            LoadingPill(
                !opening && history.isStarting && !history.timeline.hasMessages,
                label = "Starting",
                containerColor = MaterialTheme.colorScheme.background,
                testTag = "loading-layer",
                modifier = Modifier.align(Alignment.TopCenter).padding(top = topClearance + 8.dp),
            )
        }
    }
}
