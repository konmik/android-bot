package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.viewModelArguments
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.node.Ref
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.coerceIn
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.stateful.speech.DictationState
import com.zoffl.mybot.util.Result
import com.mikepenz.markdown.compose.LocalImageTransformer
import com.mikepenz.markdown.compose.LocalMarkdownAnimations
import com.mikepenz.markdown.compose.LocalMarkdownAnnotator
import com.mikepenz.markdown.compose.LocalMarkdownColors
import com.mikepenz.markdown.compose.LocalMarkdownComponents
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.LocalMarkdownExtendedSpans
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
import com.mikepenz.markdown.compose.LocalMarkdownPadding
import com.mikepenz.markdown.compose.LocalMarkdownTypography
import com.mikepenz.markdown.compose.LocalReferenceLinkHandler
import com.mikepenz.markdown.compose.MarkdownSuccess
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.m3.elements.MarkdownCheckBox
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.NoOpImageTransformerImpl
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.markdownAnnotator
import com.mikepenz.markdown.model.markdownExtendedSpans
import com.mikepenz.markdown.model.markdownInlineContent
import com.mikepenz.markdown.model.markdownPadding
import com.mikepenz.markdown.model.parseMarkdown
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.model.State
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.components.AppOutlinedButton
import com.zoffl.mybot.ui.components.LoadingPill

private data class HistoryViewportAnchor(
    val visibleItemKey: String,
    val viewportOffset: Int,
    val firstLoadedItemKey: String?,
    val previousPageRevision: Long,
    val previousHistoryError: String?,
)

private data class SubmittedTurnPlacement(val turnKey: String, val listIndex: Int, val isFirstTurn: Boolean, val bubbleHeight: Int?)

private data class CompletedReply(val turnKey: String, val rows: List<ChatTimelineItem>)

private data class ChatListRow(val item: ChatTimelineItem, val turnKey: String, val isLastInTurn: Boolean)

private data class ChatScrollState(
    val previouslyAtTail: Boolean = false,
    val followingReplies: Boolean = true,
    val previousViewportHeight: Int = 0,
)

private fun interface AssistantContentPlacementListener {
    fun onContentPlaced(content: String, heightPx: Int)
}

private enum class ChatRowContentType {
    UserMessage,
    AssistantMessage,
    UserImage,
    AssistantImage,
    Tools,
    HistoryStatus,
    ReservedSpacer,
}

private fun ChatTimelineRow.contentType(): ChatRowContentType = when (this) {
    is ChatTimelineRow.Message -> if (role == ChatRole.User) ChatRowContentType.UserMessage else ChatRowContentType.AssistantMessage
    is ChatTimelineRow.Image -> if (role == ChatRole.User) ChatRowContentType.UserImage else ChatRowContentType.AssistantImage
    is ChatTimelineRow.Tools -> ChatRowContentType.Tools
}

@Composable
fun ChatScreen(
    onBack: () -> Unit = {},
    destination: Destination.Chat = Destination.Chat(),
    model: ChatViewModel = koinViewModel(key = "chat-${destination.projectFolder}", extras = viewModelArguments { putString("project-folder", destination.projectFolder) }),
) {
    val state by model.state.collectAsState()
    Box(Modifier.fillMaxSize()) {
        when (val current = state) {
            is ChatUiState.Failed -> Column { Text(current.error); AppOutlinedButton(onClick = onBack) { Text("Back") } }
            is ChatUiState.Conversation -> {
                ChatContent(state = current, onBack = onBack, chatModel = model)
                LoadingPill(
                    current.opening,
                    label = "Opening",
                    containerColor = MaterialTheme.colorScheme.background,
                    testTag = "loading-layer",
                    modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 68.dp),
                )
            }
        }
    }
}

private data class ChatActionFlags(
    val sendEnabled: Boolean,
    val steerEnabled: Boolean,
    val stopEnabled: Boolean,
    val clearEnabled: Boolean,
    val attachEnabled: Boolean,
    val dictationEnabled: Boolean,
)

private data class ChatBusyState(
    val sending: Boolean,
    val steering: Boolean,
    val stopping: Boolean,
    val clearing: Boolean,
    val isImporting: Boolean,
)

private data class InitialLayoutTransition(val extraTopPaddingPx: Int, val listState: LazyListState)

private data class RevealSyncResult(
    val replyToReveal: CompletedReply?,
    val clearRowKeyAwaitingScroll: Boolean,
)

private sealed interface HistoryAnchorAction {
    data object Keep : HistoryAnchorAction
    data object Clear : HistoryAnchorAction
    data class ScrollAndClear(val listIndex: Int, val offset: Int) : HistoryAnchorAction
}

private sealed interface ReplyRevealScrollAction {
    data object None : ReplyRevealScrollAction
    data class ScrollToItem(val listIndex: Int) : ReplyRevealScrollAction
    data class ScrollBy(val pixels: Float) : ReplyRevealScrollAction
}

private fun decodeImages(encoded: List<String>): List<ChatImage> =
    encoded.chunked(2).filter { it.size == 2 }.map { ChatImage(it[0], it[1]) }

private fun encodeImages(images: List<ChatImage>): List<String> =
    images.flatMap { listOf(it.path, it.mimeType) }

private fun hasDraftContent(draftText: String, attachments: List<ChatImage>): Boolean =
    draftText.isNotBlank() || attachments.isNotEmpty()

private fun isIdleForDraftActions(busy: ChatBusyState): Boolean =
    !busy.clearing && !busy.isImporting

private fun isIdleForClear(busy: ChatBusyState): Boolean =
    !busy.sending && !busy.steering && isIdleForDraftActions(busy)

private fun isIdleForAttach(busy: ChatBusyState): Boolean =
    isIdleForClear(busy) && !busy.stopping

private fun isEnabledWhenIdle(enabled: Boolean, busy: Boolean): Boolean =
    enabled && !busy

private fun isEnabledWhenReady(enabled: Boolean, ready: Boolean): Boolean =
    enabled && ready

private fun canSubmitDraft(enabled: Boolean, active: Boolean, busy: ChatBusyState, hasContent: Boolean): Boolean =
    isEnabledWhenIdle(enabled, active) && hasContent && isIdleForDraftActions(busy)

private fun computeChatActionFlags(
    topBar: ChatTopBarState,
    composer: ChatComposerState,
    busy: ChatBusyState,
    hasContent: Boolean,
): ChatActionFlags = ChatActionFlags(
    sendEnabled = canSubmitDraft(composer.sendEnabled, busy.sending, busy, hasContent),
    steerEnabled = canSubmitDraft(composer.steerEnabled, busy.steering, busy, hasContent),
    stopEnabled = isEnabledWhenIdle(topBar.stopEnabled, busy.stopping),
    clearEnabled = isEnabledWhenReady(topBar.clearEnabled, isIdleForClear(busy)),
    attachEnabled = isEnabledWhenReady(composer.attachEnabled, isIdleForAttach(busy)),
    dictationEnabled = isEnabledWhenIdle(composer.dictationEnabled, busy.clearing),
)

private fun idleDictationTranscript(dictation: DictationState) =
    (dictation as? DictationState.Idle)?.transcript

private fun hasChatError(chatError: String?, requestError: String?): Boolean =
    chatError != null || requestError != null

private fun isDraftEmpty(draftText: String, savedAttachments: List<String>): Boolean =
    draftText.isEmpty() && savedAttachments.isEmpty()

private fun matchesSubmittedPrompt(
    rejected: ChatPrompt,
    submittedText: String?,
    submittedAttachments: List<String>,
    editedAfterSubmit: Boolean,
): Boolean {
    if (submittedText == null) return true
    return !editedAfterSubmit && ChatPrompt(submittedText, decodeImages(submittedAttachments)) == rejected
}

private fun shouldRestoreRejectedPrompt(
    rejected: ChatPrompt,
    submittedText: String?,
    submittedAttachments: List<String>,
    editedAfterSubmit: Boolean,
    draftText: String,
    savedAttachments: List<String>,
): Boolean = isDraftEmpty(draftText, savedAttachments) &&
    matchesSubmittedPrompt(rejected, submittedText, submittedAttachments, editedAfterSubmit)

private fun importFailureMessage(failure: Exception): String =
    failure.message ?: "Could not attach the image."

private suspend fun runAttachmentImport(
    import: suspend () -> Result<ChatImage, String>,
): Result<ChatImage, String> = coroutineScope {
    try {
        import()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.Failure(importFailureMessage(failure))
    }
}

private suspend fun runSequentially(vararg steps: suspend () -> Unit) = coroutineScope {
    for (step in steps) step()
}

private suspend fun awaitFrames(count: Int) = coroutineScope {
    repeat(count) { withFrameNanos { } }
}

private fun isInitialLayoutReadyToSettle(useReverseHistoryLayout: Boolean, initialRowMeasurementsReady: Boolean): Boolean =
    useReverseHistoryLayout && initialRowMeasurementsReady

private fun shouldTrackHistoryAnchor(useReverseHistoryLayout: Boolean, loadingHistory: Boolean): Boolean =
    !useReverseHistoryLayout && loadingHistory

private fun pruneRowCaches(
    rows: List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
    measuredMessages: MutableMap<String, Pair<String, Int>>,
    reservedRowHeights: MutableMap<String, Int>,
) {
    val activeKeys = rows.mapTo(HashSet(rows.size)) { it.item.key }
    parsedMessages.keys.retainAll(activeKeys)
    measuredMessages.keys.retainAll(activeKeys)
    reservedRowHeights.keys.retainAll(activeKeys)
}

private fun isParsedUpToDate(parsedMessages: Map<String, State.Success>, key: String, text: String): Boolean =
    parsedMessages[key]?.content == text

private fun unparsedAssistantEntry(
    entry: ChatListRow,
    parsedMessages: Map<String, State.Success>,
): Pair<String, String>? {
    val row = entry.item.row as? ChatTimelineRow.Message ?: return null
    if (row.role != ChatRole.Assistant || isParsedUpToDate(parsedMessages, entry.item.key, row.text)) return null
    return entry.item.key to row.text
}

private fun pendingAssistantMarkdown(
    rows: List<ChatListRow>,
    parsedMessages: Map<String, State.Success>,
): List<Pair<String, String>> = rows.asReversed().mapNotNull { unparsedAssistantEntry(it, parsedMessages) }

private fun matchesMessageText(row: ChatListRow, key: String, text: String): Boolean {
    if (row.item.key != key) return false
    return hasTimelineMessageText(row.item.row, text)
}

private fun hasTimelineMessageText(row: ChatTimelineRow, text: String): Boolean =
    if (row is ChatTimelineRow.Message) row.text == text else false

private fun isRowTextCurrent(rows: List<ChatListRow>, key: String, text: String): Boolean =
    rows.any { matchesMessageText(it, key, text) }

private fun storeParsedMarkdownIfCurrent(
    key: String,
    text: String,
    parsed: State.Success?,
    latestRows: List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
) {
    if (parsed == null || isParsedUpToDate(parsedMessages, key, text)) return
    if (isRowTextCurrent(latestRows, key, text)) parsedMessages[key] = parsed
}

private suspend fun parseMarkdownOnDefault(
    text: String,
    flavour: GFMFlavourDescriptor,
): State.Success? = withContext(Dispatchers.Default) {
    val parseContext = currentCoroutineContext()
    val parser = MarkdownParser(flavour, cancellationToken = CancellationToken { parseContext.ensureActive() })
    val result = parseMarkdown(text, flavour = flavour, parser = parser)
    parseContext.ensureActive()
    result as? State.Success
}

private suspend fun parseSingleAssistantMessage(
    key: String,
    text: String,
    flavour: GFMFlavourDescriptor,
    getLatestRows: () -> List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
) = coroutineScope {
    currentCoroutineContext().ensureActive()
    if (isParsedUpToDate(parsedMessages, key, text)) return@coroutineScope
    val parsed = parseMarkdownOnDefault(text, flavour)
    currentCoroutineContext().ensureActive()
    storeParsedMarkdownIfCurrent(key, text, parsed, getLatestRows(), parsedMessages)
}

private suspend fun parsePendingAssistantMessages(
    pending: List<Pair<String, String>>,
    getLatestRows: () -> List<ChatListRow>,
    parsedMessages: MutableMap<String, State.Success>,
) = coroutineScope {
    val flavour = GFMFlavourDescriptor()
    for ((key, text) in pending) {
        parseSingleAssistantMessage(key, text, flavour, getLatestRows, parsedMessages)
    }
}

private fun usableViewportHeight(layout: LazyListLayoutInfo): Int =
    layout.viewportSize.height - if (layout.reverseLayout) layout.beforeContentPadding else layout.afterContentPadding

private fun isTailItemInView(layout: LazyListLayoutInfo, lastRowListIndex: Int): Boolean {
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

private fun captureScrollSnapshot(listState: LazyListState, lastRowListIndex: Int): Triple<Int, Boolean, Boolean> {
    val layout = listState.layoutInfo
    return Triple(
        usableViewportHeight(layout),
        isListAtTail(listState, layout, lastRowListIndex),
        isAtRestAtBottom(listState, layout),
    )
}

private fun shouldUpdateAtTail(currentViewportHeight: Int, previousViewportHeight: Int): Boolean =
    currentViewportHeight > 0 && currentViewportHeight == previousViewportHeight

private fun applyScrollSnapshot(
    current: ChatScrollState,
    currentViewportHeight: Int,
    atTail: Boolean,
    atRestAtBottom: Boolean,
): ChatScrollState = current.copy(
    previouslyAtTail = if (shouldUpdateAtTail(currentViewportHeight, current.previousViewportHeight)) atTail else current.previouslyAtTail,
    followingReplies = atRestAtBottom || current.followingReplies,
)

private fun currentScrollState(ref: Ref<ChatScrollState>): ChatScrollState =
    ref.value ?: ChatScrollState()

private fun computeInitialLayoutTransition(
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

private fun cacheNewestMarkdown(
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

private fun isStickingToBottom(useReverseHistoryLayout: Boolean, canScrollForward: Boolean): Boolean =
    !useReverseHistoryLayout && !canScrollForward

private fun computeNextFollowing(
    hasNewSubmittedTurn: Boolean,
    stickToBottomNow: Boolean,
    isScrollInProgress: Boolean,
    currentFollowing: Boolean,
): Boolean {
    if (hasNewSubmittedTurn) return true
    if (stickToBottomNow && !isScrollInProgress) return true
    return currentFollowing
}

private fun syncReplyReveal(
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

private fun resolveAwaitingScrollAfterSync(current: String?, clear: Boolean): String? =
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

private fun computeAwaitingScrollKey(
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

private fun canScrollToAwaitingRow(
    newestAssistantMessageMeasured: Boolean,
    rowKeyAwaitingScroll: String?,
    newestRowKey: String?,
): Boolean = newestAssistantMessageMeasured && rowKeyAwaitingScroll != null && rowKeyAwaitingScroll == newestRowKey

private fun didViewportResize(viewportHeight: Int, previousViewportHeight: Int): Boolean =
    viewportHeight > 0 && previousViewportHeight != 0 && viewportHeight != previousViewportHeight

private fun isResizedAtBottom(
    useReverseHistoryLayout: Boolean,
    reservedTurnKey: String?,
    currentScroll: ChatScrollState,
    viewportHeight: Int,
): Boolean = !useReverseHistoryLayout && reservedTurnKey == null &&
    currentScroll.previouslyAtTail && didViewportResize(viewportHeight, currentScroll.previousViewportHeight)

private fun tailItemSize(layout: LazyListLayoutInfo, newestRowKey: String?): Int =
    layout.visibleItemsInfo.lastOrNull { it.key == newestRowKey }?.size ?: 0

private fun indexOfRowKey(rows: List<ChatListRow>, key: String): Int =
    rows.indexOfFirst { it.item.key == key }

private fun listIndexWithOlderHeader(rowIndex: Int, hasOlderMessages: Boolean): Int =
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

private fun nextSubmittedPlacement(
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

private fun computeScrollRequest(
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

private fun computePreviouslyAtTail(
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

private fun computeNextScrollState(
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
): HistoryViewportAnchor? {
    val item = firstNonLoadingItem(listState.layoutInfo) ?: return null
    return HistoryViewportAnchor(
        visibleItemKey = item.key.toString(),
        viewportOffset = item.offset,
        firstLoadedItemKey = firstLoadedItemKey,
        previousPageRevision = history.pageRevision,
        previousHistoryError = history.historyError,
    )
}

private fun isSameAnchor(
    anchor: HistoryViewportAnchor?,
    currentAnchor: HistoryViewportAnchor?,
): Boolean {
    if (anchor == null) return false
    return currentAnchor == anchor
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
    if (anchor != null) snapshotFlow { getAnchor() != anchor }.first { it }
}

private suspend fun loadOlderMessagesOnce(
    listState: LazyListState,
    onRequestOlderMessages: suspend () -> Result<Unit, String>,
    getHistory: () -> ChatHistoryState,
    getFirstLoadedItemKey: () -> String?,
    getAnchor: () -> HistoryViewportAnchor?,
    setAnchor: (HistoryViewportAnchor?) -> Unit,
) {
    var anchor: HistoryViewportAnchor? = null
    runSequentially(
        { awaitNearTopForOlderMessages(listState, getHistory, getAnchor) },
        {
            anchor = captureHistoryAnchor(listState, getFirstLoadedItemKey(), getHistory())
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

private suspend fun animateToSubmittedTurn(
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

private fun decideHistoryAnchorAction(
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

private suspend fun applyHistoryAnchorAction(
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

private fun activeReplyToReveal(pendingReply: CompletedReply?, loadingHistory: Boolean): CompletedReply? =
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

private fun computeReplyRevealScroll(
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

private suspend fun revealCompletedReply(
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

private fun updateSubmittedBubbleHeight(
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

private fun markdownCacheCandidate(
    displayedMarkdown: State,
    content: String,
    cachedMarkdown: State.Success?,
): State.Success? {
    if (displayedMarkdown !is State.Success) return null
    if (displayedMarkdown.content != content || cachedMarkdown?.content == content) return null
    return displayedMarkdown
}

private fun measuredMarkdownContent(displayedMarkdown: State, fallbackContent: String): String? =
    if (displayedMarkdown is State.Success) displayedMarkdown.content
    else measuredFallbackMarkdownContent(displayedMarkdown, fallbackContent)

private fun measuredFallbackMarkdownContent(displayedMarkdown: State, fallbackContent: String): String? =
    if (displayedMarkdown is State.Error) fallbackContent else null

private fun handleMarkdownPlaced(
    itemKey: String,
    content: String,
    heightPx: Int,
    displayedMarkdown: State,
    cachedCandidate: State.Success?,
    parsedMessages: MutableMap<String, State.Success>,
    onContentPlaced: AssistantContentPlacementListener?,
) {
    if (cachedCandidate != null) parsedMessages[itemKey] = cachedCandidate
    if (onContentPlaced == null) return
    val measuredContent = measuredMarkdownContent(displayedMarkdown, content) ?: return
    onContentPlaced.onContentPlaced(measuredContent, heightPx)
}

private fun markdownPlacementModifier(
    itemKey: String,
    content: String,
    displayedMarkdown: State,
    cachedCandidate: State.Success?,
    parsedMessages: MutableMap<String, State.Success>,
    onContentPlaced: AssistantContentPlacementListener?,
): Modifier {
    if (onContentPlaced == null && cachedCandidate == null) return Modifier
    return Modifier.onPlaced { coordinates ->
        handleMarkdownPlaced(itemKey, content, coordinates.size.height, displayedMarkdown, cachedCandidate, parsedMessages, onContentPlaced)
    }
}

@Composable
fun ChatContent(
    state: ChatUiState.Conversation,
    onBack: () -> Unit = {},
    chatModel: ChatViewModel,
) {
    val history = state.history
    val topBar = state.topBar
    val composer = state.composer
    val cwd = history.cwd
    var draftText by rememberSaveable(cwd) { mutableStateOf("") }
    var savedAttachments by rememberSaveable(cwd) { mutableStateOf(emptyList<String>()) }
    val attachments = remember(savedAttachments) { decodeImages(savedAttachments) }
    var selectionStart by rememberSaveable(cwd) { mutableStateOf(draftText.length) }
    var selectionEnd by rememberSaveable(cwd) { mutableStateOf(draftText.length) }
    var composition by remember(cwd) { mutableStateOf<TextRange?>(null) }
    var draftRevision by remember(cwd) { mutableStateOf(0L) }
    var submittedText by rememberSaveable(cwd) { mutableStateOf<String?>(null) }
    var submittedAttachments by rememberSaveable(cwd) { mutableStateOf(emptyList<String>()) }
    var editedAfterSubmit by rememberSaveable(cwd) { mutableStateOf(false) }
    var sending by remember(cwd) { mutableStateOf(false) }
    var steering by remember(cwd) { mutableStateOf(false) }
    var stopping by remember(cwd) { mutableStateOf(false) }
    var clearing by remember(cwd) { mutableStateOf(false) }
    var requestError by remember(cwd) { mutableStateOf<String?>(null) }
    var isImporting by remember(cwd) { mutableStateOf(false) }
    var attachmentError by remember(cwd) { mutableStateOf<String?>(null) }
    var importGeneration by remember(cwd) { mutableStateOf(0L) }
    var clearGeneration by rememberSaveable(cwd) { mutableStateOf(0) }
    var awaitingImagePicker by rememberSaveable(cwd) { mutableStateOf(false) }
    var pendingCaptureId by rememberSaveable(cwd) { mutableStateOf<String?>(null) }
    var awaitingSubmittedTurn by remember(cwd) { mutableStateOf(false) }
    val actionScope = rememberCoroutineScope()

    LaunchedEffect(chatModel, cwd) {
        chatModel.rejectedPrompts.collect { rejected ->
            awaitingSubmittedTurn = false
            if (shouldRestoreRejectedPrompt(rejected, submittedText, submittedAttachments, editedAfterSubmit, draftText, savedAttachments)) {
                draftText = rejected.text
                savedAttachments = encodeImages(rejected.images)
                selectionStart = rejected.text.length
                selectionEnd = rejected.text.length
                composition = null
                draftRevision++
                editedAfterSubmit = true
            }
        }
    }

    val transcript = idleDictationTranscript(composer.dictation)
    LaunchedEffect(transcript?.id) {
        if (transcript != null && chatModel.consumeDictation(transcript.id)) {
            val currentSelection = TextRange(selectionStart, selectionEnd).coerceIn(0, draftText.length)
            val inserted = ChatDraftPrompt(draftText, currentSelection).insertDictation(transcript.text)
            draftText = inserted.text
            selectionStart = inserted.selection.start
            selectionEnd = inserted.selection.end
            composition = null
            draftRevision++
            editedAfterSubmit = true
        }
    }

    val busy = ChatBusyState(sending, steering, stopping, clearing, isImporting)
    val flags = computeChatActionFlags(topBar, composer, busy, hasDraftContent(draftText, attachments))

    fun clearDraft() {
        draftText = ""
        savedAttachments = emptyList()
        selectionStart = 0
        selectionEnd = 0
        composition = null
        draftRevision++
    }

    fun setSubmitting(isSteer: Boolean, value: Boolean) {
        if (isSteer) steering = value else sending = value
    }

    fun finishSubmit(revision: Long, result: Result<Unit, String>) {
        when (result) {
            is Result.Success -> {
                if (draftRevision == revision) clearDraft()
                awaitingSubmittedTurn = true
            }
            is Result.Failure -> requestError = result.error
        }
    }

    suspend fun dispatchPrompt(isSteer: Boolean, prompt: ChatPrompt): Result<Unit, String> =
        if (isSteer) chatModel.steer(prompt) else chatModel.send(prompt)

    fun submitDraft(isSteer: Boolean) {
        val allowed = if (isSteer) flags.steerEnabled else flags.sendEnabled
        if (!allowed) return
        val prompt = ChatPrompt(draftText, attachments)
        val revision = draftRevision
        setSubmitting(isSteer, true)
        requestError = null
        submittedText = prompt.text
        submittedAttachments = encodeImages(prompt.images)
        editedAfterSubmit = false
        actionScope.launch {
            try {
                finishSubmit(revision, dispatchPrompt(isSteer, prompt))
            } finally {
                setSubmitting(isSteer, false)
            }
        }
    }

    fun finishImport(generation: Long, result: Result<ChatImage, String>) {
        if (importGeneration != generation) return
        when (result) {
            is Result.Success -> {
                savedAttachments = encodeImages(decodeImages(savedAttachments) + result.value)
                draftRevision++
                editedAfterSubmit = true
            }
            is Result.Failure -> attachmentError = result.error
        }
    }

    fun clearImporting(generation: Long) {
        if (importGeneration == generation) isImporting = false
    }

    fun startImport(import: suspend () -> Result<ChatImage, String>) {
        val generation = ++importGeneration
        isImporting = true
        attachmentError = null
        actionScope.launch {
            try {
                finishImport(generation, runAttachmentImport(import))
            } finally {
                clearImporting(generation)
            }
        }
    }

    fun finishClear(revision: Long, result: Result<Unit, String>) {
        when (result) {
            is Result.Success -> {
                if (draftRevision == revision) clearDraft()
                editedAfterSubmit = true
                clearGeneration++
                importGeneration++
                attachmentError = null
                awaitingImagePicker = false
                pendingCaptureId = null
            }
            is Result.Failure -> requestError = result.error
        }
    }

    ChatConversationLayout(
        history = history,
        opening = state.opening,
        awaitingSubmittedTurn = awaitingSubmittedTurn,
        hasError = hasChatError(composer.chatError, requestError),
        onSubmittedTurnShown = { awaitingSubmittedTurn = false },
        onRequestOlderMessages = chatModel::loadOlder,
        topBar = {
            ChatTopBar(
                state = topBar,
                virtualScreenPreview = state.virtualScreenPreview,
                stopEnabled = flags.stopEnabled,
                clearEnabled = flags.clearEnabled,
                requestError = requestError,
                onBack = onBack,
                onTogglePreview = chatModel::toggleVirtualScreenPreview,
                onAttachPreviewSurface = chatModel::attachVirtualScreenSurface,
                onDetachPreviewSurface = chatModel::detachVirtualScreenSurface,
                onStop = {
                    if (!flags.stopEnabled) return@ChatTopBar
                    stopping = true
                    requestError = null
                    actionScope.launch {
                        try {
                            val result = chatModel.stop()
                            if (result is Result.Failure) requestError = result.error
                        } finally {
                            stopping = false
                        }
                    }
                },
                onClear = {
                    if (!flags.clearEnabled) return@ChatTopBar
                    clearing = true
                    requestError = null
                    val revision = draftRevision
                    actionScope.launch {
                        try {
                            finishClear(revision, chatModel.clearChat())
                        } finally {
                            clearing = false
                        }
                    }
                },
            )
        },
        composerContent = {
            val selection = TextRange(selectionStart, selectionEnd).coerceIn(0, draftText.length)
            val editorValue = TextFieldValue(
                draftText,
                selection,
                composition?.takeIf { it.max <= draftText.length && !it.collapsed },
            )
            ChatPromptComposer(
                state = composer,
                attachments = attachments,
                isImporting = isImporting,
                sendEnabled = flags.sendEnabled,
                steerEnabled = flags.steerEnabled,
                dictationEnabled = flags.dictationEnabled,
                editorValue = editorValue,
                onEditorValueChange = { value ->
                    selectionStart = value.selection.start
                    selectionEnd = value.selection.end
                    composition = value.composition
                    if (draftText != value.text) {
                        draftText = value.text
                        draftRevision++
                        editedAfterSubmit = true
                    }
                },
                onRemoveAttachment = { image ->
                    savedAttachments = encodeImages(attachments.filterNot { it.path == image.path })
                    draftRevision++
                    editedAfterSubmit = true
                },
                onSend = { submitDraft(isSteer = false) },
                onSteer = { submitDraft(isSteer = true) },
                onToggleDictation = chatModel::toggleDictation,
                onCancelDictation = chatModel::cancelDictation,
            ) {
                ImageAttachmentMenu(
                    cwd = cwd,
                    enabled = flags.attachEnabled,
                    error = attachmentError,
                    getClearGeneration = { clearGeneration },
                    getAwaitingImagePicker = { awaitingImagePicker },
                    onAwaitingImagePickerChange = { awaitingImagePicker = it },
                    getPendingCaptureId = { pendingCaptureId },
                    onPendingCaptureIdChange = { pendingCaptureId = it },
                    onCreateCameraCapture = chatModel::createCameraCapture,
                    onImportPickedImage = { uri -> startImport { chatModel.importAttachment(uri) } },
                    onImportCameraCapture = { id -> startImport { chatModel.importCameraCapture(id) } },
                    onError = { attachmentError = it },
                )
            }
        },
    )
}

private val UserBubbleShape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 6.dp, bottomStart = 18.dp)
private val ChatImageShape = RoundedCornerShape(12.dp)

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
    val onSurfaceColor = MaterialTheme.colorScheme.onSurface
    val messageTextStyle = remember(onSurfaceColor) {
        TextStyle(
            color = onSurfaceColor,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.Normal,
            fontSize = 15.sp,
            lineHeight = 24.sp,
        )
    }
    val markdownColors = markdownColor()
    val markdownTypography = markdownTypography(
        h1 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold) },
        h2 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold) },
        h3 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold) },
        h4 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold) },
        h5 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold) },
        h6 = remember(messageTextStyle) { messageTextStyle.copy(fontSize = 14.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold) },
        text = messageTextStyle,
        paragraph = messageTextStyle,
        ordered = messageTextStyle,
        inlineCode = messageTextStyle,
        code = remember(messageTextStyle) { messageTextStyle.copy(fontFamily = FontFamily.Monospace) },
    )
    val markdownPadding = markdownPadding()
    val markdownDimens = markdownDimens(codeBackgroundCornerSize = 8.dp)
    val markdownAnimations = markdownAnimations(animateTextSize = { this })
    val markdownExtendedSpans = markdownExtendedSpans()
    val markdownInlineContent = markdownInlineContent()
    val markdownImageTransformer = remember { NoOpImageTransformerImpl() }
    val markdownAnnotator = remember { markdownAnnotator() }
    val markdownComponents = remember {
        markdownComponents(checkbox = { MarkdownCheckBox(it.content, it.node, it.typography.text) })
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
            if (displayedRows.isEmpty()) {
                EmptyChatContent(
                    isGeneralChat = history.isGeneralChat,
                    botDetails = history.botDetails,
                    modifier = Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance),
                )
            } else {
                val extraHistoryTopPadding = with(density) { extraTopPaddingPx.toDp() }
                val overrideBottom = if (preserveComposerClearance) bottomClearance else null
                val listContentPadding = remember(barPadding, extraHistoryTopPadding, overrideBottom) {
                    object : PaddingValues by PaddingValues(horizontal = 16.dp) {
                        override fun calculateTopPadding() = barPadding.calculateTopPadding() + 16.dp + extraHistoryTopPadding

                        override fun calculateBottomPadding() =
                            overrideBottom ?: (barPadding.calculateBottomPadding() + 16.dp)
                    }
                }
                CompositionLocalProvider(
                    LocalMarkdownPadding provides markdownPadding,
                    LocalMarkdownDimens provides markdownDimens,
                    LocalMarkdownColors provides markdownColors,
                    LocalMarkdownTypography provides markdownTypography,
                    LocalImageTransformer provides markdownImageTransformer,
                    LocalMarkdownAnnotator provides markdownAnnotator,
                    LocalMarkdownExtendedSpans provides markdownExtendedSpans,
                    LocalMarkdownInlineContent provides markdownInlineContent,
                    LocalMarkdownComponents provides markdownComponents,
                    LocalMarkdownAnimations provides markdownAnimations,
                ) {
                    LazyColumn(
                        state = historyListState,
                        reverseLayout = useReverseHistoryLayout,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = listContentPadding,
                        verticalArrangement = Arrangement.spacedBy(16.dp, if (useReverseHistoryLayout) Alignment.Bottom else Alignment.Top),
                    ) {
                        if (history.hasOlderMessages && !useReverseHistoryLayout) {
                            item(key = "history-loading", contentType = ChatRowContentType.HistoryStatus) {
                                HistoryStatus(loading = !opening && history.loadingHistory, error = history.historyError)
                            }
                        }
                        items(
                            items = displayedRows,
                            key = { it.item.key },
                            contentType = { it.item.row.contentType() },
                        ) { entry ->
                            val item = entry.item
                            val inReservedTurn = item.key in reservedRowKeys
                            val rowPaddingModifier = if (entry.isLastInTurn) Modifier else Modifier.padding(bottom = 4.dp)
                            when (val row = item.row) {
                                is ChatTimelineRow.Message -> {
                                    if (row.role == ChatRole.User) {
                                        val measureUserBubble = inReservedTurn || submittedPlacement?.turnKey == item.key
                                        UserMessageRow(
                                            text = row.text,
                                            textStyle = messageTextStyle,
                                            modifier = rowPaddingModifier,
                                            onHeightMeasured = if (measureUserBubble) { height ->
                                                handleUserHeightMeasured(
                                                    item.key,
                                                    height,
                                                    inReservedTurn,
                                                    ::recordReservedRowHeight,
                                                    ::updateSubmissionBubbleHeight,
                                                )
                                            } else null,
                                        )
                                    } else {
                                        val trackInitialOrNewest = useReverseHistoryLayout || item.key == newestRowKey
                                        val trackReveal = item.key in revealRowKeys
                                        val placementListener = if (trackInitialOrNewest || inReservedTurn || trackReveal) {
                                            AssistantContentPlacementListener { measuredContent, height ->
                                                handleAssistantContentPlaced(
                                                    item.key,
                                                    row.text,
                                                    measuredContent,
                                                    height,
                                                    trackInitialOrNewest,
                                                    inReservedTurn,
                                                    trackReveal,
                                                    measuredMessages,
                                                    settledReplyRows,
                                                    ::recordReservedRowHeight,
                                                )
                                            }
                                        } else null
                                        AssistantMarkdownRow(
                                            itemKey = item.key,
                                            content = row.text,
                                            parsedMessages = parsedMessages,
                                            newestMarkdownState = if (item.key == newestRowKey) newestMarkdownState else null,
                                            parseImmediately = useReverseHistoryLayout,
                                            components = markdownComponents,
                                            modifier = rowPaddingModifier,
                                            onContentPlaced = placementListener,
                                        )
                                    }
                                }
                                is ChatTimelineRow.Image -> {
                                    val trackReveal = item.key in revealRowKeys
                                    val measureImage = inReservedTurn || (row.role == ChatRole.User && submittedPlacement?.turnKey == item.key) || trackReveal
                                    Box(
                                        rowPaddingModifier.fillMaxWidth(),
                                        contentAlignment = if (row.role == ChatRole.User) Alignment.CenterEnd else Alignment.CenterStart,
                                    ) {
                                        ChatImagePreview(
                                            row.image,
                                            Modifier.heightIn(max = 240.dp).clip(ChatImageShape).then(
                                                if (measureImage) {
                                                    Modifier.onPlaced { coordinates ->
                                                        handleImagePlaced(
                                                            item.key,
                                                            row,
                                                            coordinates.size.height,
                                                            inReservedTurn,
                                                            trackReveal,
                                                            settledReplyRows,
                                                            ::recordReservedRowHeight,
                                                            ::updateSubmissionBubbleHeight,
                                                        )
                                                    }
                                                } else Modifier,
                                            ),
                                            backgroundColor = MaterialTheme.colorScheme.background,
                                        )
                                    }
                                }
                                is ChatTimelineRow.Tools -> {
                                    Box(
                                        rowPaddingModifier.fillMaxWidth().then(
                                            if (inReservedTurn) {
                                                Modifier.onPlaced { coordinates ->
                                                    recordReservedRowHeight(item.key, coordinates.size.height)
                                                }
                                            } else Modifier,
                                        ),
                                    ) {
                                        ToolTimeline(row.timeline)
                                    }
                                }
                            }
                        }
                        if (showReservedSpacer) {
                            item(key = "reserved-turn-spacer", contentType = ChatRowContentType.ReservedSpacer) {
                                Spacer(Modifier.fillMaxWidth().height(reservedSpacerHeight))
                            }
                        }
                        if (history.hasOlderMessages && useReverseHistoryLayout) {
                            item(key = "history-loading", contentType = ChatRowContentType.HistoryStatus) {
                                HistoryStatus(loading = !opening && history.loadingHistory, error = history.historyError)
                            }
                        }
                    }
                }
            }
            val starting = history.isStarting
            val startingWithoutMessages = !opening && starting && !history.timeline.hasMessages
            LoadingPill(
                startingWithoutMessages,
                label = "Starting",
                containerColor = MaterialTheme.colorScheme.background,
                testTag = "loading-layer",
                modifier = Modifier.align(Alignment.TopCenter).padding(top = topClearance + 8.dp),
            )
        }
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
                    text.ifEmpty { "..." },
                    modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp),
                    style = textStyle,
                )
            }
        }
    }
}

private fun cachedMarkdownIfCurrent(cachedMarkdown: State.Success, content: String): State.Success? =
    if (cachedMarkdown.content == content) cachedMarkdown else null

private fun matchingCachedMarkdown(cachedMarkdown: State.Success?, content: String): State.Success? =
    if (cachedMarkdown != null) cachedMarkdownIfCurrent(cachedMarkdown, content) else null

private fun preResolvedMarkdown(
    content: String,
    cachedMarkdown: State.Success?,
    newestMarkdownState: State?,
): State? = newestMarkdownState ?: matchingCachedMarkdown(cachedMarkdown, content)

private fun fallbackLoadingMarkdown(parsed: State, cachedMarkdown: State.Success?): State =
    cachedMarkdown ?: parsed

private fun preferCachedWhileLoading(parsed: State, cachedMarkdown: State.Success?): State =
    if (parsed is State.Loading) fallbackLoadingMarkdown(parsed, cachedMarkdown) else parsed

@Composable
private fun resolveDisplayedMarkdown(
    content: String,
    cachedMarkdown: State.Success?,
    newestMarkdownState: State?,
    parseImmediately: Boolean,
): State {
    val preResolved = preResolvedMarkdown(content, cachedMarkdown, newestMarkdownState)
    if (preResolved != null) return preResolved
    val parsed = rememberMarkdownState(content, retainState = true, immediate = parseImmediately).state.collectAsState().value
    return preferCachedWhileLoading(parsed, cachedMarkdown)
}

@Composable
private fun AssistantMarkdownRow(
    itemKey: String,
    content: String,
    parsedMessages: MutableMap<String, State.Success>,
    newestMarkdownState: State?,
    parseImmediately: Boolean,
    components: MarkdownComponents,
    modifier: Modifier = Modifier,
    onContentPlaced: AssistantContentPlacementListener? = null,
) {
    val cachedMarkdown = parsedMessages[itemKey]
    val displayedMarkdown = resolveDisplayedMarkdown(content, cachedMarkdown, newestMarkdownState, parseImmediately)
    val cachedCandidate = markdownCacheCandidate(displayedMarkdown, content, cachedMarkdown)
    val placementModifier = markdownPlacementModifier(itemKey, content, displayedMarkdown, cachedCandidate, parsedMessages, onContentPlaced)
    val contentModifier = Modifier.fillMaxWidth().then(placementModifier)
    SelectionContainer(modifier) {
        CompositionLocalProvider(LocalReferenceLinkHandler provides displayedMarkdown.referenceLinkHandler) {
            when (displayedMarkdown) {
                is State.Success -> MarkdownSuccess(displayedMarkdown, components, contentModifier)
                else -> Box(contentModifier)
            }
        }
    }
}

@Composable
private fun HistoryStatus(loading: Boolean, error: String?) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        else LoadingPill(loading, label = "Loading", testTag = "content-reload-progress")
    }
}
