package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.input.key.key
import com.zoffl.mybot.ui.viewModelArguments
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatRow
import com.zoffl.mybot.stateful.chat.ChatRole
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.model.State
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import com.zoffl.mybot.ui.Destination
import com.zoffl.mybot.ui.components.LoadingLayer
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.zoffl.mybot.stateful.chat.ChatTool
import androidx.compose.foundation.lazy.LazyRow

private data class HistoryViewportAnchor(
    val visibleTurnKey: String,
    val viewportOffset: Int,
    val firstLoadedTurnKey: String?,
    val previousHistoryCursor: String?,
    val previousHistoryError: String?,
)

private data class SubmittedTurnPlacement(val turnKey: String, val listIndex: Int, val isFirstTurn: Boolean, val bubbleHeight: Int?)

@Composable
fun ChatScreen(
    onBack: () -> Unit = {},
    destination: Destination.Chat = Destination.Chat(),
    routeModel: ChatRouteViewModel = koinViewModel(key = "chat-route-${destination.projectFolder}", extras = viewModelArguments { putString("project-folder", destination.projectFolder) }),
) {
    val route by routeModel.state.collectAsState()
    LifecycleStartEffect(routeModel) {
        routeModel.resume()
        onStopOrDispose { }
    }
    LifecycleResumeEffect(route.setupRequired) {
        if (route.setupRequired) onBack()
        onPauseOrDispose { }
    }
    val cwd = route.cwd
    Box(Modifier.fillMaxSize()) {
        if (cwd == null && route.error != null) {
            Column { Text(route.error!!); TextButton(onClick = onBack) { Text("Back") } }
        } else if (cwd != null) {
            ProjectChatContent(onBack, ProjectChatLaunch(cwd, route.routeId))
        }
        LoadingLayer(route.isOpeningProject && cwd == null, Modifier.matchParentSize())
    }
}

@Composable
private fun ProjectChatContent(
    onBack: () -> Unit,
    launch: ProjectChatLaunch,
    model: ChatViewModel = koinViewModel(key = "chat-composer-${launch.routeId}-${launch.cwd}", extras = viewModelArguments { putString("cwd", launch.cwd); putString("route-id", launch.routeId) }),
) {
    ChatContent(onBack = onBack, chatModel = model)
}

@Composable
fun ChatContent(
    onBack: () -> Unit = {},
    chatModel: ChatViewModel,
) {
    val screenState by chatModel.state.collectAsState()
    val contextError = screenState.contextError
    if (contextError != null) {
        Column { Text(contextError); TextButton(onClick = onBack) { Text("Back") } }
        return
    }
    val conversation = screenState.chat
    val bannerMessage = screenState.routeOrOperationError ?: screenState.scheduledRunCount.takeIf { it > 0 }
        ?.let { "$it scheduled task${if (it == 1) "" else "s"}" }
    val projectName = screenState.projectName
    val projectOpeningInProgress = screenState.projectOpeningInProgress
    val cwd = conversation.cwd
    var awaitingSubmittedTurn by remember(cwd) { mutableStateOf(false) }
    var previousBottomClearance by remember(cwd) { mutableStateOf(0.dp) }
    val currentCwd by rememberUpdatedState(cwd)
    val composerState = screenState.composer
    val prompt = composerState.prompt
    val attachments = composerState.attachments
    val dictation by produceState(DictationState(), chatModel) {
        chatModel.observeDictation { value = it }
    }
    val sendEnabled = screenState.canSubmit && !dictation.recognitionInProgress
    val activity = LocalActivity.current
    DisposableEffect(chatModel, activity) {
        chatModel.onChatContentShown()
        onDispose {
            chatModel.onChatContentDisposed(discardDraft = currentCwd != cwd,
                recreatingActivity = activity?.isChangingConfigurations == true)
        }
    }
    val actionScope = rememberCoroutineScope()
    val onSendPrompt: () -> Unit = {
        if (sendEnabled) actionScope.launch { if (chatModel.submit()) awaitingSubmittedTurn = true }
    }
    val chronologicalRows = remember(conversation.messages) { conversation.items }
    val precedingScreenshotToolsByRow = remember(chronologicalRows) {
        buildMap {
            var previousScreenshotTool: ChatTool? = null
            for ((key, row) in chronologicalRows) {
                previousScreenshotTool?.let { put(key, it) }
                (row as? ChatRow.Tools)?.tools?.lastOrNull { it.name == "phone" && it.images.isNotEmpty() }?.let { previousScreenshotTool = it }
            }
        }
    }
    val newestRowKey = chronologicalRows.lastOrNull()?.key
    var previousNewestRowKey by remember(cwd) { mutableStateOf(newestRowKey) }
    var historyBoundaryRowKey by remember(cwd) { mutableStateOf(chronologicalRows.firstOrNull()?.key) }
    val chronologicalTurns = remember(conversation.messages, historyBoundaryRowKey) { chatTurns(conversation, historyBoundaryRowKey) }
    val newestUserTurnKey = chronologicalTurns.lastOrNull { turn ->
        when (val row = turn.rows.first().row) {
            is ChatRow.Message -> row.role == ChatRole.User
            is ChatRow.Image -> row.role == ChatRole.User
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
    val lastTurnListIndex = chronologicalTurns.lastIndex + if (conversation.hasOlderMessages) 1 else 0
    val parsedMessages = remember(cwd) { mutableMapOf<String, State.Success>() }
    val measuredMessages = remember(cwd) { mutableStateMapOf<String, Pair<String, Int>>() }
    val newestAssistant = (chronologicalRows.lastOrNull()?.row as? ChatRow.Message)?.takeIf { it.role == ChatRole.Assistant }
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
            historyAnchor = HistoryViewportAnchor(it.key.toString(), it.offset, chronologicalTurns.firstOrNull()?.key, conversation.historyCursor, conversation.historyError)
        }
        actionScope.launch { chatModel.loadOlder() }
    }
    val showConversationLoading = conversation.phase == ChatPhase.Starting && conversation.messages.isEmpty() || conversation.loadingHistory
    val initialReverseLayout = if (useReverseHistoryLayout) historyListState.layoutInfo else null
    val initialTurnMeasurementsReady = initialReverseLayout != null && initialReverseLayout.visibleItemsInfo.isNotEmpty() &&
        initialReverseLayout.visibleItemsInfo.all { visible ->
            displayedTurns.getOrNull(visible.index)?.rows?.all { item ->
                val row = item.row as? ChatRow.Message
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
    val previouslyAtBottom = remember(historyListState) { mutableStateOf(false) }
    val stickToBottom = !useReverseHistoryLayout && !historyListState.canScrollForward
    val newestAssistantMessageMeasured = newestAssistant == null ||
        measuredMessages[newestRowKey]?.first == newestAssistant.text
    val chatShape = RoundedCornerShape(8.dp)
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
        if (!useReverseHistoryLayout && conversation.loadingHistory &&
            (anchor == null || anchor.firstLoadedTurnKey == chronologicalTurns.firstOrNull()?.key)) {
            visibleTurnPosition?.let { (key, offset) ->
                historyAnchor = HistoryViewportAnchor(key, offset, chronologicalTurns.firstOrNull()?.key, conversation.historyCursor, conversation.historyError)
            }
        }
        val keys = chronologicalRows.mapTo(mutableSetOf()) { it.key }
        parsedMessages.keys.retainAll(keys)
        measuredMessages.keys.retainAll(keys)
        if (newestRowKey != null && newestMarkdownState is State.Success) {
            parsedMessages[newestRowKey] = newestMarkdownState
        }
        if (!useReverseHistoryLayout && reservedTurnKey == null && newestRowKey != previousNewestRowKey &&
            newestRowKey != null && stickToBottom && conversation.phase == ChatPhase.Ready
        ) {
            rowKeyAwaitingScroll = newestRowKey
        }
        val canScrollToNewestRow = newestAssistantMessageMeasured && rowKeyAwaitingScroll != null && rowKeyAwaitingScroll == newestRowKey
        val resizedAtBottom = !useReverseHistoryLayout && reservedTurnKey == null && previouslyAtBottom.value && previousViewportHeight.value != 0 &&
            viewportHeight != previousViewportHeight.value
        val tailSize = historyListState.layoutInfo.visibleItemsInfo.lastOrNull { it.key == chronologicalTurns.lastOrNull()?.key }?.size ?: 0
        val turnKeyToPlace = newestUserTurnKey.takeIf { hasNewSubmittedTurn || submittedPlacement != null }
        submittedPlacement = turnKeyToPlace?.let { key ->
            val index = chronologicalTurns.indexOfFirst { it.key == key }
            SubmittedTurnPlacement(key, index + if (conversation.hasOlderMessages) 1 else 0,
                index == 0 && !conversation.hasOlderMessages, submittedPlacement?.bubbleHeight.takeUnless { hasNewSubmittedTurn })
        }
        val scrollRequest = when {
            submittedPlacement != null -> null
            canScrollToNewestRow -> lastTurnListIndex to tailSize
            resizedAtBottom -> lastTurnListIndex to tailSize
            else -> null
        }
        if (hasNewSubmittedTurn) {
            awaitingSubmittedTurn = false
            reserveLatestTurn = true
            positioningInitialHistory = false
        }
        scrollRequest?.let { (index, offset) -> historyListState.requestScrollToItem(index, offset) }
        if (canScrollToNewestRow || hasNewSubmittedTurn) rowKeyAwaitingScroll = null
        previousNewestRowKey = newestRowKey
        previousUserTurnKey = newestUserTurnKey
        previousViewportHeight.value = viewportHeight
        previouslyAtBottom.value = stickToBottom
    }
    LaunchedEffect(historyListState, chronologicalTurns.firstOrNull()?.key, chronologicalTurns.size, conversation.hasOlderMessages,
        conversation.loadingHistory, conversation.historyCursor, conversation.historyError, historyAnchor) {
        val anchor = historyAnchor ?: return@LaunchedEffect
        if (conversation.loadingHistory) return@LaunchedEffect
        if (anchor.firstLoadedTurnKey != chronologicalTurns.firstOrNull()?.key || !conversation.hasOlderMessages) {
            val index = chronologicalTurns.indexOfFirst { it.key == anchor.visibleTurnKey }
            if (index >= 0) {
                val count = chronologicalTurns.size + if (conversation.hasOlderMessages) 1 else 0
                snapshotFlow { historyListState.layoutInfo.totalItemsCount }.first { it == count }
                historyListState.scrollToItem(index + if (conversation.hasOlderMessages) 1 else 0, -anchor.viewportOffset)
            }
            historyAnchor = null
        } else if ((conversation.historyError != null && conversation.historyError != anchor.previousHistoryError) || conversation.historyCursor != anchor.previousHistoryCursor) {
            historyAnchor = null
        }
    }
    LaunchedEffect(historyListState) {
        historyListState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) submittedPlacement = null
        }
    }
    LaunchedEffect(cwd, historyListState, submittedPlacement, measuredMiddleOffset) {
        val target = submittedPlacement ?: return@LaunchedEffect
        val middleOffset = measuredMiddleOffset ?: return@LaunchedEffect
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
        }
    }
    LaunchedEffect(historyListState, useReverseHistoryLayout, conversation.historyCursor, conversation.hasOlderMessages, conversation.loadingHistory, conversation.historyError, displayedTurns.size, historyAnchor) {
        if (!useReverseHistoryLayout && conversation.hasOlderMessages && !conversation.loadingHistory && conversation.historyError == null && historyAnchor == null) {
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
            topBar = {
                ChatTopBar(conversation.activity, conversation.activityMessage, conversation.thinkingLevel, projectName ?: "Chat", bannerMessage, onBack,
                    conversation.phase == ChatPhase.Responding, screenState.canStop, screenState.canClear && !dictation.recognitionInProgress,
                    onStop = chatModel::stop,
                    onClear = chatModel::clearChat)
            },
            composerContent = {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                ) {
                    conversation.error?.let { Text(it, modifier = Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
                    dictation.error?.let { Text(it, modifier = Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = chatShape,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(start = 10.dp, top = 4.dp, end = 8.dp, bottom = 8.dp)) {
                            if (attachments.isNotEmpty()) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(attachments, key = { it.path }) { image ->
                                        Column {
                                            ChatImagePreview(image, Modifier.size(96.dp), backgroundColor = MaterialTheme.colorScheme.surfaceContainer)
                                            TextButton(onClick = { chatModel.removeAttachment(image) }) { Text("Remove") }
                                        }
                                    }
                                }
                            }
                            Box(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                                var editing by remember(chatModel) { mutableStateOf(TextFieldValue(prompt.text, prompt.selection)) }
                                val input = editing.takeIf { it.text == prompt.text && it.selection == prompt.selection }
                                    ?: TextFieldValue(prompt.text, prompt.selection)
                                SideEffect { editing = input }
                                BasicTextField(
                                    value = input,
                                    onValueChange = { value ->
                                        editing = value
                                        chatModel.editPrompt(ChatDraftPrompt(value.text, value.selection))
                                    },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 26.dp, max = 120.dp).onPreviewKeyEvent { event ->
                                        if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed) {
                                            if (event.type == KeyEventType.KeyDown) onSendPrompt()
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                    textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Default, fontSize = 16.sp, lineHeight = 24.sp),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    enabled = !projectOpeningInProgress && conversation.phase != ChatPhase.Failed,
                                    maxLines = 5,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                    keyboardActions = KeyboardActions(onSend = { onSendPrompt() }),
                                    decorationBox = { inner ->
                                        Box {
                                            if (input.text.isEmpty()) Text("Message", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp, fontFamily = FontFamily.Default)
                                            inner()
                                        }
                                    },
                                )
                            }
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                ImageAttachmentMenu(
                                    routeId = screenState.routeId,
                                    cwd = cwd,
                                    enabled = !projectOpeningInProgress && conversation.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) && screenState.canAttachImages,
                                    composerState = composerState,
                                    viewModel = chatModel,
                                    lastChatClearId = screenState.lastChatClearId,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (conversation.phase == ChatPhase.Responding) {
                                        TextButton(onClick = { actionScope.launch { if (chatModel.steer()) awaitingSubmittedTurn = true } }, enabled = screenState.canSteer && !dictation.recognitionInProgress) { Text("Steer") }
                                    }
                                    DictationButton(
                                        phase = dictation.phase,
                                        enabled = screenState.canDictate,
                                        onToggle = chatModel::toggleDictation,
                                        onScreenResumedChanged = chatModel::setDictationResumed,
                                    )
                                    FilledIconButton(onClick = onSendPrompt, enabled = sendEnabled, shape = chatShape, modifier = Modifier.size(36.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            },
        ) { topClearance, measuredBottomClearance ->
            val bottomClearance = if (awaitingSubmittedTurn && !hasNewSubmittedTurn && conversation.rejectedPrompt == null &&
                conversation.error == null && conversation.phase != ChatPhase.Failed) previousBottomClearance else measuredBottomClearance
            SideEffect { previousBottomClearance = bottomClearance }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val turnMinimumHeight = (maxHeight - topClearance - bottomClearance).coerceAtLeast(0.dp)
                val reservedBubbleHeight = submittedPlacement?.bubbleHeight ?: measuredMessages[reservedTurnKey]?.second ?: 0
                val firstTurnReserved = reservedTurnKey == chronologicalTurns.firstOrNull()?.key && !conversation.hasOlderMessages
                val reservedTurnMinimumHeight = turnMinimumHeight + with(density) {
                    if (firstTurnReserved) 0.dp else (reservedBubbleHeight - (turnMinimumHeight / 2).roundToPx()).coerceAtLeast(0).toDp()
                }
                SideEffect { measuredMiddleOffset = with(density) { (turnMinimumHeight / 2).roundToPx() } }
                if (displayedTurns.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Start a conversation", style = MaterialTheme.typography.titleLarge)
                            Text("Your messages stay in this conversation.", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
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
                        if (conversation.hasOlderMessages && !useReverseHistoryLayout) {
                            item(key = "history-loading") { HistoryStatus(conversation, onLoadOlderMessages) }
                        }
                        items(displayedTurns, key = { it.key }) { turn ->
                            Column(
                                modifier = Modifier.fillMaxWidth().heightIn(min = if (turn.key == reservedTurnKey) reservedTurnMinimumHeight else 0.dp),
                                verticalArrangement = Arrangement.spacedBy(20.dp),
                            ) {
                                turn.rows.forEach { item ->
                                    key(item.key) {
                                        when (val row = item.row) {
                                            is ChatRow.Message -> {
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
                                                    SelectionContainer {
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
                                            is ChatRow.Image -> Box(Modifier.fillMaxWidth(), contentAlignment = if (row.role == ChatRole.User) Alignment.CenterEnd else Alignment.CenterStart) {
                                                ChatImagePreview(row.image, Modifier.heightIn(max = 240.dp).clip(RoundedCornerShape(12.dp)).onPlaced { coordinates ->
                                                    if (row.role == ChatRole.User) measuredMessages[item.key] = row.image.path to coordinates.size.height
                                                    submittedPlacement?.takeIf { row.role == ChatRole.User && it.turnKey == item.key && it.bubbleHeight != coordinates.size.height }?.let {
                                                        submittedPlacement = it.copy(bubbleHeight = coordinates.size.height)
                                                    }
                                                }, backgroundColor = MaterialTheme.colorScheme.background)
                                            }
                                            is ChatRow.Tools -> ToolTimeline(row.tools, precedingScreenshotToolsByRow[item.key])
                                        }
                                    }
                                }
                            }
                        }
                        if (conversation.hasOlderMessages && useReverseHistoryLayout) {
                            item(key = "history-loading") { HistoryStatus(conversation, onLoadOlderMessages) }
                        }

                    }
                }
                LoadingLayer(showConversationLoading || screenState.composer.attachmentImportInProgress, Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance))
            }
        }
    }
}

@Composable
private fun HistoryStatus(conversation: ChatState, onLoadOlderMessages: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (conversation.historyError != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(conversation.historyError, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onLoadOlderMessages) { Text("Retry") }
            }
        }
    }
}



@Composable
private fun ChatBody(
    modifier: Modifier,
    topBar: @Composable () -> Unit,
    composerContent: @Composable () -> Unit,
    historyContent: @Composable (Dp, Dp) -> Unit,
) {
    SubcomposeLayout(modifier) { constraints ->
        val header = subcompose("top-bar", topBar).single().measure(constraints.copy(minHeight = 0))
        val input = subcompose("composer", composerContent).single().measure(constraints.copy(minHeight = 0))
        val content = subcompose("history") {
            historyContent(header.height.toDp() + 16.dp, input.height.toDp() + 16.dp)
        }.single().measure(constraints)
        layout(constraints.maxWidth, constraints.maxHeight) {
            content.placeRelative(0, 0)
            header.placeRelative(0, 0)
            input.placeRelative(0, constraints.maxHeight - input.height)
        }
    }
}
