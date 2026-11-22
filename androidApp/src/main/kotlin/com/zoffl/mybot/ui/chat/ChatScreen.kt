package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import com.zoffl.mybot.ui.viewModelArguments
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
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
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.model.State
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.ui.components.ContentReloadProgress
import androidx.lifecycle.compose.LifecycleResumeEffect

private data class HistoryViewportAnchor(
    val visibleTurnKey: String,
    val viewportOffset: Int,
    val firstLoadedTurnKey: String?,
    val previousPageRevision: Long,
    val previousHistoryError: String?,
)

private data class SubmittedTurnPlacement(val turnKey: String, val listIndex: Int, val isFirstTurn: Boolean, val bubbleHeight: Int?)

private data class CompletedReply(val turnKey: String, val rows: List<ChatTimelineItem>)

private data class ReplyRowBounds(val top: Int, val bottom: Int)

private fun LayoutCoordinates.replyRowBounds(): ReplyRowBounds {
    val top = positionInParent().y.roundToInt()
    return ReplyRowBounds(top, top + size.height)
}

@Composable
fun ChatScreen(
    onBack: () -> Unit = {},
    destination: Destination.Chat = Destination.Chat(),
    routeModel: ChatRouteViewModel = koinViewModel(key = "chat-route-${destination.projectFolder}", extras = viewModelArguments { putString("project-folder", destination.projectFolder) }),
) {
    val route by routeModel.state.collectAsState()
    LifecycleResumeEffect(route.setupRequired) {
        if (route.setupRequired) onBack()
        onPauseOrDispose { }
    }
    val cwd = route.cwd
    Box(Modifier.fillMaxSize()) {
        if (cwd == null && route.error != null) {
            Column { Text(route.error!!); TextButton(onClick = onBack) { Text("Back") } }
        } else if (cwd != null) {
            ProjectChatContent(onBack, cwd, destination.projectFolder)
        }
        LoadingLayer(route.isOpeningProject && cwd == null, Modifier.matchParentSize())
    }
}

@Composable
private fun ProjectChatContent(
    onBack: () -> Unit,
    cwd: String,
    projectFolder: String?,
    model: ChatViewModel = koinViewModel(key = "chat-composer-$cwd", extras = viewModelArguments {
        putString("cwd", cwd)
        putString("project-folder", projectFolder)
    }),
) {
    ChatContent(onBack = onBack, chatModel = model)
}

@Composable
fun ChatContent(
    onBack: () -> Unit = {},
    chatModel: ChatViewModel,
) {
    val screenState by chatModel.state.collectAsState()
    val context = screenState.context
    val contextError = context.error
    if (contextError != null) {
        Column { Text(contextError); TextButton(onClick = onBack) { Text("Back") } }
        return
    }
    val history = screenState.history
    val cwd = history.cwd
    val composerState = screenState.composer
    var awaitingSubmittedTurn by remember(cwd) { mutableStateOf(false) }
    val currentCwd by rememberUpdatedState(cwd)
    val activity = LocalActivity.current
    DisposableEffect(chatModel, activity) {
        chatModel.onChatContentShown()
        onDispose {
            chatModel.onChatContentDisposed(discardDraft = currentCwd != cwd,
                recreatingActivity = activity?.isChangingConfigurations == true)
        }
    }
    val actionScope = rememberCoroutineScope()
    screenState.ChatConversationLayout(
        awaitingSubmittedTurn = awaitingSubmittedTurn,
        onSubmittedTurnShown = { awaitingSubmittedTurn = false },
        onRequestOlderMessages = { actionScope.launch { chatModel.loadOlder() } },
        topBar = {
            screenState.ChatTopBar(
                onBack = onBack,
                onStop = chatModel::stop,
                onClear = chatModel::clearChat,
            )
        },
        composerContent = { compact ->
            val text = composerState.draft.text
            var selectionStart by rememberSaveable(chatModel) { mutableStateOf(text.length) }
            var selectionEnd by rememberSaveable(chatModel) { mutableStateOf(text.length) }
            var composition by remember(chatModel) { mutableStateOf<TextRange?>(null) }
            var handledRestoration by rememberSaveable(chatModel) { mutableStateOf<String?>(null) }
            val restorationId = composerState.draftRestorationId
            val restored = restorationId != null && restorationId != handledRestoration
            val selection = if (restored) TextRange(text.length) else TextRange(selectionStart, selectionEnd).coerceIn(0, text.length)
            val editorValue = TextFieldValue(text, selection, composition?.takeIf { !restored && it.max <= text.length && !it.collapsed })
            SideEffect {
                selectionStart = selection.start
                selectionEnd = selection.end
                composition = editorValue.composition
                handledRestoration = restorationId
            }
            val transcript = composerState.dictation.transcript
            LaunchedEffect(transcript?.id, text) {
                if (transcript != null) {
                    val currentSelection = TextRange(selectionStart, selectionEnd).coerceIn(0, text.length)
                    val inserted = ChatDraftPrompt(text, currentSelection).insertDictation(transcript.text)
                    if (chatModel.applyDictation(transcript.id, text, inserted.text)) {
                        selectionStart = inserted.selection.start
                        selectionEnd = inserted.selection.end
                        composition = null
                    }
                }
            }
            screenState.ChatPromptComposer(
                compact = compact,
                editorValue = editorValue,
                onEditorValueChange = { value ->
                    selectionStart = value.selection.start
                    selectionEnd = value.selection.end
                    composition = value.composition
                    chatModel.editPrompt(value.text)
                },
                onRemoveAttachment = chatModel::removeAttachment,
                onSend = { actionScope.launch { if (chatModel.submit()) awaitingSubmittedTurn = true } },
                onSteer = { actionScope.launch { if (chatModel.steer()) awaitingSubmittedTurn = true } },
                onToggleDictation = chatModel::toggleDictation,
                onDictationResumedChanged = chatModel::setDictationResumed,
            ) {
                screenState.ImageAttachmentMenu(
                    onImagePicked = chatModel::onImagePicked,
                    onCameraResult = chatModel::onCameraResult,
                    onPrepareCameraCapture = chatModel::prepareCameraCapture,
                    onRestoreCameraCapture = chatModel::restoreCameraCapture,
                    onImagePickerLaunchFailed = chatModel::onImagePickerLaunchFailed,
                    onCameraLaunchFailed = chatModel::onCameraLaunchFailed,
                )
            }
        },
    )
}

@Composable
private fun ChatUiState.ChatConversationLayout(
    awaitingSubmittedTurn: Boolean,
    onSubmittedTurnShown: () -> Unit,
    onRequestOlderMessages: () -> Unit,
    topBar: @Composable () -> Unit,
    composerContent: @Composable (Boolean) -> Unit,
) {
    val cwd = history.cwd
    var previousComposerHeight by remember(cwd) { mutableStateOf(0.dp) }
    val chronologicalRows = remember(history.timeline.turns) { history.timeline.turns.flatMap { it.rows } }
    val newestRowKey = chronologicalRows.lastOrNull()?.key
    var previousNewestRowKey by remember(cwd) { mutableStateOf(newestRowKey) }
    var historyBoundaryRowKey by remember(cwd) { mutableStateOf(chronologicalRows.firstOrNull()?.key) }
    val chronologicalTurns = remember(history.timeline.turns, historyBoundaryRowKey) {
        val boundary = historyBoundaryRowKey ?: return@remember history.timeline.turns
        history.timeline.turns.flatMap { turn ->
            val rowIndex = turn.rows.indexOfFirst { it.key == boundary }
            if (rowIndex > 0) {
                listOf(turn.copy(rows = turn.rows.take(rowIndex)), ChatTurn(boundary, turn.rows.drop(rowIndex)))
            } else listOf(turn)
        }
    }
    val newestUserTurnKey = chronologicalTurns.lastOrNull { turn ->
        when (val row = turn.rows.first().row) {
            is ChatTimelineRow.Message -> row.role == ChatRole.User
            is ChatTimelineRow.Image -> row.role == ChatRole.User
            else -> false
        }
    }?.key
    var previousUserTurnKey by remember(cwd) { mutableStateOf(newestUserTurnKey) }
    var reserveLatestTurn by remember(cwd) { mutableStateOf(false) }
    var submittedPlacement by remember(cwd) { mutableStateOf<SubmittedTurnPlacement?>(null) }
    var measuredMiddleOffset by remember(cwd) { mutableStateOf<Int?>(null) }
    val previousTailRowIndex = chronologicalRows.indexOfFirst { it.key == previousNewestRowKey }
    val newUserRowIndex = chronologicalRows.indexOfFirst { it.key == newestUserTurnKey }
    val hasNewSubmittedTurn = newestUserTurnKey != null && newestUserTurnKey != previousUserTurnKey &&
        (awaitingSubmittedTurn || previousTailRowIndex in 0..<newUserRowIndex)
    val reservedTurnKey = newestUserTurnKey.takeIf { hasNewSubmittedTurn || reserveLatestTurn }
    var positioningInitialHistory by remember(cwd) { mutableStateOf(true) }
    var extraTopPaddingPx by remember(cwd) { mutableStateOf(0) }
    var initialLayoutSettled by remember(cwd) { mutableStateOf(false) }
    val useReverseHistoryLayout = positioningInitialHistory && !hasNewSubmittedTurn
    val density = LocalDensity.current
    val displayedTurns = remember(chronologicalTurns, useReverseHistoryLayout) {
        if (useReverseHistoryLayout) chronologicalTurns.asReversed() else chronologicalTurns
    }
    var activeHistoryListState by remember(cwd) { mutableStateOf(LazyListState()) }
    val historyListState = activeHistoryListState
    val lastTurnListIndex = chronologicalTurns.lastIndex + if (history.hasOlderMessages) 1 else 0
    var settledSubmission by remember(historyListState) { mutableStateOf<Pair<SubmittedTurnPlacement, Int>?>(null) }
    var followingReplies by remember(cwd) { mutableStateOf(true) }
    val completion = history.completedAssistantMessage
    val completedMessageId = completion?.messageId
    val completionId = completion?.durableId
    val newestIsCompletedReply = completedMessageId != null &&
        chronologicalRows.lastOrNull()?.messageKey == "message:$completedMessageId"
    var observedCompletionId by remember(cwd) { mutableStateOf(completionId) }
    val latestTurn = chronologicalTurns.lastOrNull()
    val completedReply = remember(completedMessageId, latestTurn) {
        if (completedMessageId == null || latestTurn == null) return@remember null
        val rows = latestTurn.rows.filter { item ->
            item.messageKey == "message:$completedMessageId" && when (val row = item.row) {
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
    val revealBounds = remember(cwd, pendingReply) { mutableStateMapOf<String, ReplyRowBounds>() }
    val parsedMessages = remember(cwd) { mutableMapOf<String, State.Success>() }
    val measuredMessages = remember(cwd) { mutableStateMapOf<String, Pair<String, Int>>() }
    val newestAssistant = (chronologicalRows.lastOrNull()?.row as? ChatTimelineRow.Message)?.takeIf { it.role == ChatRole.Assistant }
    val newestMarkdown = key(cwd, newestRowKey) {
        newestAssistant?.let { rememberMarkdownState(it.text, retainState = true, immediate = true) }
    }
    val newestMarkdownState = newestMarkdown?.state?.collectAsState()?.value
    var rowKeyAwaitingScroll by remember(cwd) { mutableStateOf<String?>(null) }
    var historyAnchor by remember(cwd) { mutableStateOf<HistoryViewportAnchor?>(null) }
    val visibleTurnPosition = remember(historyListState) {
        derivedStateOf {
            historyListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "history-loading" }?.let { it.key.toString() to it.offset }
        }
    }.value
    val onLoadOlderMessages: () -> Unit = {
        historyListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "history-loading" }?.let {
            historyAnchor = HistoryViewportAnchor(it.key.toString(), it.offset, chronologicalTurns.firstOrNull()?.key, history.pageRevision, history.historyError)
        }
        onRequestOlderMessages()
    }
    val initialReverseLayout = if (useReverseHistoryLayout) historyListState.layoutInfo else null
    val initialTurnMeasurementsReady = initialReverseLayout != null && initialReverseLayout.visibleItemsInfo.isNotEmpty() &&
        initialReverseLayout.visibleItemsInfo.all { visible ->
            displayedTurns.getOrNull(visible.index)?.rows?.all { item ->
                val row = item.row as? ChatTimelineRow.Message
                row?.role != ChatRole.Assistant || measuredMessages[item.key]?.first == row.text
            } ?: true
        }
    LaunchedEffect(useReverseHistoryLayout, initialReverseLayout?.viewportSize, initialTurnMeasurementsReady) {
        initialLayoutSettled = false
        if (useReverseHistoryLayout && initialTurnMeasurementsReady) {
            withFrameNanos { }
            withFrameNanos { }
            initialLayoutSettled = true
        }
    }
    val viewportHeight = remember(historyListState) {
        derivedStateOf {
            val layout = historyListState.layoutInfo
            layout.viewportSize.height - if (layout.reverseLayout) layout.beforeContentPadding else layout.afterContentPadding
        }
    }.value
    val previousViewportHeight = remember(historyListState) { mutableStateOf(0) }
    val previouslyAtTail = remember(historyListState) { mutableStateOf(false) }
    val tailInView = remember(historyListState, lastTurnListIndex) {
        derivedStateOf {
            val layout = historyListState.layoutInfo
            val lastTurn = layout.visibleItemsInfo.lastOrNull()
            !layout.reverseLayout && lastTurn != null && lastTurn.index == lastTurnListIndex &&
                lastTurn.offset + lastTurn.size <= layout.viewportEndOffset
        }
    }.value
    val stickToBottom = !useReverseHistoryLayout && !historyListState.canScrollForward
    val atRestAtBottom = stickToBottom && !historyListState.isScrollInProgress
    val newestAssistantMessageMeasured = newestAssistant == null ||
        measuredMessages[newestRowKey]?.first == newestAssistant.text
    SideEffect {
        if (historyBoundaryRowKey == null) historyBoundaryRowKey = chronologicalRows.firstOrNull()?.key
        if (initialLayoutSettled && initialTurnMeasurementsReady) {
            val topItem = initialReverseLayout.visibleItemsInfo.last()
            val offset = topItem.offset + topItem.size - initialReverseLayout.viewportEndOffset + initialReverseLayout.afterContentPadding
            extraTopPaddingPx = (-offset).coerceAtLeast(0)
            activeHistoryListState = LazyListState(initialReverseLayout.totalItemsCount - 1 - topItem.index, offset.coerceAtLeast(0))
            positioningInitialHistory = false
        }
        val anchor = historyAnchor
        if (!useReverseHistoryLayout && history.loadingHistory &&
            (anchor == null || anchor.firstLoadedTurnKey == chronologicalTurns.firstOrNull()?.key)) {
            visibleTurnPosition?.let { (key, offset) ->
                historyAnchor = HistoryViewportAnchor(key, offset, chronologicalTurns.firstOrNull()?.key, history.pageRevision, history.historyError)
            }
        }
        val keys = chronologicalRows.mapTo(mutableSetOf()) { it.key }
        parsedMessages.keys.retainAll(keys)
        measuredMessages.keys.retainAll(keys)
        if (newestRowKey != null && newestMarkdownState is State.Success) {
            parsedMessages[newestRowKey] = newestMarkdownState
        }
        if (hasNewSubmittedTurn || atRestAtBottom) followingReplies = true
        if (replyToReveal != completedReply) replyToReveal = null
        if (completionId != observedCompletionId) {
            observedCompletionId = completionId
            if (!useReverseHistoryLayout && followingReplies) {
                replyToReveal = completedReply
                if (completedReply != null) rowKeyAwaitingScroll = null
            }
        }
        if (replyToReveal == null && !newestIsCompletedReply && !useReverseHistoryLayout && reservedTurnKey == null &&
            newestRowKey != previousNewestRowKey && newestRowKey != null && stickToBottom && history.phase == ChatPhase.Ready
        ) {
            rowKeyAwaitingScroll = newestRowKey
        }
        val canScrollToNewestRow = newestAssistantMessageMeasured && rowKeyAwaitingScroll != null && rowKeyAwaitingScroll == newestRowKey
        val resizedAtBottom = !useReverseHistoryLayout && reservedTurnKey == null && previouslyAtTail.value && previousViewportHeight.value != 0 &&
            viewportHeight != previousViewportHeight.value
        val layout = historyListState.layoutInfo
        val tailSize = layout.visibleItemsInfo.lastOrNull { it.key == chronologicalTurns.lastOrNull()?.key }?.size ?: 0
        val turnKeyToPlace = newestUserTurnKey.takeIf { hasNewSubmittedTurn || submittedPlacement != null }
        submittedPlacement = turnKeyToPlace?.let { key ->
            val index = chronologicalTurns.indexOfFirst { it.key == key }
            SubmittedTurnPlacement(key, index + if (history.hasOlderMessages) 1 else 0,
                index == 0 && !history.hasOlderMessages, submittedPlacement?.bubbleHeight.takeUnless { hasNewSubmittedTurn })
        }
        val scrollRequest = when {
            submittedPlacement != null || replyToReveal != null -> null
            canScrollToNewestRow -> lastTurnListIndex to tailSize
            resizedAtBottom -> {
                val usableEndOffset = layout.viewportEndOffset - layout.afterContentPadding
                lastTurnListIndex to (tailSize - usableEndOffset.coerceAtMost(0))
            }
            else -> null
        }
        if (hasNewSubmittedTurn) {
            onSubmittedTurnShown()
            reserveLatestTurn = true
            positioningInitialHistory = false
        }
        scrollRequest?.let { (index, offset) -> historyListState.requestScrollToItem(index, offset) }
        if (canScrollToNewestRow || hasNewSubmittedTurn) rowKeyAwaitingScroll = null
        previousNewestRowKey = newestRowKey
        previousUserTurnKey = newestUserTurnKey
        previousViewportHeight.value = viewportHeight
        previouslyAtTail.value = stickToBottom || tailInView || (resizedAtBottom && scrollRequest != null)
    }
    LaunchedEffect(historyListState, chronologicalTurns.firstOrNull()?.key, chronologicalTurns.size, history.hasOlderMessages,
        history.loadingHistory, history.pageRevision, history.historyError, historyAnchor) {
        val anchor = historyAnchor ?: return@LaunchedEffect
        if (history.loadingHistory) return@LaunchedEffect
        if (anchor.firstLoadedTurnKey != chronologicalTurns.firstOrNull()?.key || !history.hasOlderMessages) {
            val index = chronologicalTurns.indexOfFirst { it.key == anchor.visibleTurnKey }
            if (index >= 0) {
                val count = chronologicalTurns.size + if (history.hasOlderMessages) 1 else 0
                snapshotFlow { historyListState.layoutInfo.totalItemsCount }.first { it == count }
                historyListState.scrollToItem(index + if (history.hasOlderMessages) 1 else 0, -anchor.viewportOffset)
            }
            historyAnchor = null
        } else if ((history.historyError != null && history.historyError != anchor.previousHistoryError) || history.pageRevision != anchor.previousPageRevision) {
            historyAnchor = null
        }
    }
    LaunchedEffect(historyListState) {
        historyListState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                submittedPlacement = null
                followingReplies = false
                replyToReveal = null
            }
        }
    }
    LaunchedEffect(cwd, historyListState, submittedPlacement, measuredMiddleOffset) {
        val target = submittedPlacement ?: return@LaunchedEffect
        val middleOffset = measuredMiddleOffset ?: return@LaunchedEffect
        settledSubmission = null
        val targetTop = if (target.isFirstTurn) 0 else middleOffset - (target.bubbleHeight ?: 0)
        snapshotFlow { historyListState.layoutInfo }.first {
            !it.reverseLayout && it.totalItemsCount > target.listIndex
        }
        val addedSpace = (targetTop - extraTopPaddingPx).coerceAtLeast(0)
        if (addedSpace > 0) {
            extraTopPaddingPx += addedSpace
            historyListState.requestScrollToItem(historyListState.firstVisibleItemIndex, historyListState.firstVisibleItemScrollOffset + addedSpace)
            withFrameNanos { }
        }
        historyListState.animateScrollToItem(target.listIndex, extraTopPaddingPx - targetTop)
        val firstItem = historyListState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
        val removableSpace = firstItem?.let {
            extraTopPaddingPx.coerceAtMost((-it.offset).coerceAtLeast(0))
        } ?: extraTopPaddingPx
        if (removableSpace > 0) {
            extraTopPaddingPx -= removableSpace
            historyListState.requestScrollToItem(target.listIndex, extraTopPaddingPx - targetTop)
            withFrameNanos { }
        }
        settledSubmission = target to middleOffset
    }
    LaunchedEffect(historyListState, useReverseHistoryLayout, history.pageRevision, history.hasOlderMessages, history.loadingHistory, history.historyError, displayedTurns.size, historyAnchor) {
        if (!useReverseHistoryLayout && history.hasOlderMessages && !history.loadingHistory && history.historyError == null && historyAnchor == null) {
            snapshotFlow {
                historyListState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: Int.MAX_VALUE
            }.first { it <= 5 }
            onLoadOlderMessages()
        }
    }
    val messageTextStyle = TextStyle(
        color = MaterialTheme.colorScheme.onSurface,
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 24.sp,
    )
    Scaffold(
        modifier = Modifier.background(MaterialTheme.colorScheme.background).imePadding(),
        contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
    ) { insets ->
        ChatBody(
            modifier = Modifier.fillMaxSize().padding(insets),
            topBar = topBar,
            composerContent = composerContent,
        ) { topClearance, composerHeight ->
            val preserveComposerClearance = awaitingSubmittedTurn && !hasNewSubmittedTurn && history.phase != ChatPhase.Failed &&
                !composer.promptRejected && composer.error == null
            val retainedClearance = if (preserveComposerClearance) (previousComposerHeight - composerHeight).coerceAtLeast(0.dp) else 0.dp
            val bottomClearance = 16.dp + retainedClearance
            SideEffect { if (!preserveComposerClearance) previousComposerHeight = composerHeight }
            BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
                LaunchedEffect(historyListState, pendingReply, topClearance, lastTurnListIndex, history.loadingHistory) {
                    val reply = pendingReply ?: return@LaunchedEffect
                    if (history.loadingHistory) return@LaunchedEffect
                    val scroll = snapshotFlow {
                        if (historyAnchor != null || historyListState.isScrollInProgress) return@snapshotFlow null
                        val submission = submittedPlacement
                        if (submission != null && settledSubmission != (submission to measuredMiddleOffset)) return@snapshotFlow null
                        val layout = historyListState.layoutInfo
                        if (layout.reverseLayout || layout.totalItemsCount != lastTurnListIndex + 1) return@snapshotFlow null
                        val turn = layout.visibleItemsInfo.firstOrNull { it.key == reply.turnKey } ?: return@snapshotFlow 0
                        val bounds = reply.rows.map { revealBounds[it.key] ?: return@snapshotFlow null }
                        val top = turn.offset + bounds.minOf { it.top }
                        val bottom = turn.offset + bounds.maxOf { it.bottom }
                        val visibleTop = layout.viewportStartOffset + with(density) { topClearance.roundToPx() }
                        val visibleBottom = layout.viewportEndOffset - layout.afterContentPadding
                        when {
                            bottom - top > visibleBottom - visibleTop -> (bottom - visibleBottom).coerceAtLeast(0)
                            top < visibleTop -> top - visibleTop
                            bottom > visibleBottom -> bottom - visibleBottom
                            else -> 0
                        }
                    }.first { it != null } ?: return@LaunchedEffect
                    if (replyToReveal != reply) return@LaunchedEffect
                    if (scroll != 0) {
                        submittedPlacement = null
                        historyListState.scrollBy(scroll.toFloat())
                    }
                    if (replyToReveal == reply) replyToReveal = null
                }
                val turnMinimumHeight = (maxHeight - topClearance - bottomClearance).coerceAtLeast(0.dp)
                val reservedBubbleHeight = submittedPlacement?.bubbleHeight ?: measuredMessages[reservedTurnKey]?.second ?: 0
                val firstTurnReserved = reservedTurnKey == chronologicalTurns.firstOrNull()?.key && !history.hasOlderMessages
                val reservedTurnMinimumHeight = turnMinimumHeight + with(density) {
                    if (firstTurnReserved) 0.dp else (reservedBubbleHeight - (turnMinimumHeight / 2).roundToPx()).coerceAtLeast(0).toDp()
                }
                SideEffect { measuredMiddleOffset = with(density) { (turnMinimumHeight / 2).roundToPx() } }
                if (displayedTurns.isEmpty()) {
                    EmptyChatContent(
                        isGeneralChat = cwd == OPEN_CHAT_CWD,
                        botDetails = history.botDetails,
                        modifier = Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance),
                    )
                } else {
                    LazyColumn(
                        state = historyListState,
                        reverseLayout = useReverseHistoryLayout,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = topClearance + with(density) { extraTopPaddingPx.toDp() },
                            bottom = bottomClearance,
                        ),
                        verticalArrangement = Arrangement.spacedBy(16.dp, if (useReverseHistoryLayout) Alignment.Bottom else Alignment.Top),
                    ) {
                        if (history.hasOlderMessages && !useReverseHistoryLayout) {
                            item(key = "history-loading") { HistoryStatus(history.historyError) }
                        }
                        items(displayedTurns, key = { it.key }) { turn ->
                            Column(
                                modifier = Modifier.fillMaxWidth().heightIn(min = if (turn.key == reservedTurnKey) reservedTurnMinimumHeight else 0.dp),
                                verticalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                turn.rows.forEach { item ->
                                    key(item.key) {
                                        when (val row = item.row) {
                                            is ChatTimelineRow.Message -> {
                                                if (row.role == ChatRole.User) {
                                                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                                                        Surface(
                                                            modifier = Modifier.padding(start = 36.dp).onPlaced { coordinates ->
                                                                measuredMessages[item.key] = row.text to coordinates.size.height
                                                                submittedPlacement?.takeIf { it.turnKey == item.key && it.bubbleHeight != coordinates.size.height }?.let {
                                                                    submittedPlacement = it.copy(bubbleHeight = coordinates.size.height)
                                                                }
                                                            },
                                                            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 6.dp, bottomStart = 18.dp),
                                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                                        ) {
                                                            SelectionContainer {
                                                                Text(row.text.ifEmpty { "..." }, modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp), style = messageTextStyle)
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    val content = row.text
                                                    val cachedMarkdown = parsedMessages[item.key]
                                                    val parsedMarkdown = if (item.key == newestRowKey && newestMarkdownState != null) {
                                                        newestMarkdownState
                                                    } else if (cachedMarkdown?.content == content) {
                                                        cachedMarkdown
                                                    } else {
                                                        rememberMarkdownState(content, retainState = true, immediate = true).state.collectAsState().value
                                                    }
                                                    val displayedMarkdown = if (parsedMarkdown is State.Loading && cachedMarkdown != null) cachedMarkdown else parsedMarkdown
                                                    SideEffect {
                                                        if (parsedMarkdown is State.Success) parsedMessages[item.key] = parsedMarkdown
                                                    }
                                                    val measuredReply = item.key in revealRowKeys &&
                                                        (displayedMarkdown is State.Success && displayedMarkdown.content == content || displayedMarkdown is State.Error)
                                                    SelectionContainer(if (measuredReply) Modifier.onPlaced {
                                                        revealBounds[item.key] = it.replyRowBounds()
                                                    } else Modifier) {
                                                        Markdown(
                                                            state = displayedMarkdown,
                                                            animations = markdownAnimations(animateTextSize = { this }),
                                                            dimens = markdownDimens(codeBackgroundCornerSize = 8.dp),
                                                            typography = markdownTypography(
                                                                h1 = messageTextStyle.copy(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold),
                                                                h2 = messageTextStyle.copy(fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold),
                                                                h3 = messageTextStyle.copy(fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
                                                                h4 = messageTextStyle.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
                                                                h5 = messageTextStyle.copy(fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
                                                                h6 = messageTextStyle.copy(fontSize = 14.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
                                                                text = messageTextStyle,
                                                                paragraph = messageTextStyle,
                                                                inlineCode = messageTextStyle,
                                                                code = messageTextStyle.copy(fontFamily = FontFamily.Monospace),
                                                            ),
                                                            modifier = Modifier.fillMaxWidth().onPlaced {
                                                                if (displayedMarkdown is State.Success || displayedMarkdown is State.Error) {
                                                                    val measuredContent = if (displayedMarkdown is State.Success) displayedMarkdown.content else content
                                                                    measuredMessages[item.key] = measuredContent to it.size.height
                                                                }
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                            is ChatTimelineRow.Image -> Box(Modifier.fillMaxWidth().then(
                                                if (item.key in revealRowKeys) Modifier.onPlaced { revealBounds[item.key] = it.replyRowBounds() } else Modifier,
                                            ), contentAlignment = if (row.role == ChatRole.User) Alignment.CenterEnd else Alignment.CenterStart) {
                                                ChatImagePreview(row.image, Modifier.heightIn(max = 240.dp).clip(RoundedCornerShape(12.dp)).onPlaced { coordinates ->
                                                    if (row.role == ChatRole.User) measuredMessages[item.key] = row.image.path to coordinates.size.height
                                                    submittedPlacement?.takeIf { row.role == ChatRole.User && it.turnKey == item.key && it.bubbleHeight != coordinates.size.height }?.let {
                                                        submittedPlacement = it.copy(bubbleHeight = coordinates.size.height)
                                                    }
                                                }, backgroundColor = MaterialTheme.colorScheme.background)
                                            }
                                            is ChatTimelineRow.Tools -> ToolTimeline(row.timeline)
                                        }
                                    }
                                }
                            }
                        }
                        if (history.hasOlderMessages && useReverseHistoryLayout) {
                            item(key = "history-loading") { HistoryStatus(history.historyError) }
                        }

                    }
                }
                val starting = history.phase == ChatPhase.Starting
                val startingWithoutMessages = starting && !history.timeline.hasMessages
                LoadingLayer(startingWithoutMessages,
                    Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance))
                ContentReloadProgress((starting || history.loadingHistory) && !startingWithoutMessages,
                    Modifier.align(Alignment.TopCenter).padding(top = topClearance))
            }
        }
    }
}

@Composable
private fun HistoryStatus(error: String?) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
    }
}



@Composable
private fun ChatBody(
    modifier: Modifier,
    topBar: @Composable () -> Unit,
    composerContent: @Composable (Boolean) -> Unit,
    historyContent: @Composable (Dp, Dp) -> Unit,
) {
    val statusBars = WindowInsets.statusBars
    SubcomposeLayout(modifier) { constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val safeHeight = (height - statusBars.getTop(this)).coerceAtLeast(0)
        val compact = width >= 480.dp.roundToPx() && safeHeight < 220.dp.roundToPx()
        val headerWidth = if (compact) maxOf(width / 3, 200.dp.roundToPx()) else width
        val header = subcompose("top-bar", topBar).single().measure(
            constraints.copy(minWidth = headerWidth, maxWidth = headerWidth, minHeight = 0),
        )
        val composerStart = if (compact) headerWidth else 0
        val composerWidth = width - composerStart
        val composerMaxHeight = if (compact) safeHeight else height - header.height
        val input = subcompose("composer") { composerContent(compact) }.single().measure(
            constraints.copy(minWidth = composerWidth, maxWidth = composerWidth, minHeight = 0, maxHeight = composerMaxHeight),
        )
        val composerTop = constraints.maxHeight - input.height
        val content = subcompose("history") {
            historyContent(header.height.toDp() + 16.dp, input.height.toDp())
        }.single().measure(constraints.copy(minHeight = composerTop, maxHeight = composerTop))
        layout(constraints.maxWidth, constraints.maxHeight) {
            content.placeRelative(0, 0)
            header.placeRelative(0, 0)
            input.placeRelative(composerStart, composerTop)
        }
    }
}
