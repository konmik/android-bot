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

private data class HistoryViewportAnchor(val key: String, val offset: Int, val firstKey: String?, val cursor: String?, val error: String?)

private data class SubmittedTurnPlacement(val key: String, val index: Int, val first: Boolean, val bubbleHeight: Int?)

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
            ChatComposer(onBack, ChatComposerLaunch(cwd, route.routeId))
        }
        LoadingLayer(route.loading && cwd == null, Modifier.matchParentSize())
    }
}

@Composable
private fun ChatComposer(
    onBack: () -> Unit,
    launch: ChatComposerLaunch,
    model: ChatViewModel = koinViewModel(key = "chat-composer-${launch.routeId}-${launch.cwd}", extras = viewModelArguments { putString("cwd", launch.cwd); putString("route-id", launch.routeId) }),
) {
    ChatContent(onBack = onBack, composerModel = model)
}

@Composable
fun ChatContent(
    onBack: () -> Unit = {},
    composerModel: ChatViewModel,
) {
    val ui by composerModel.state.collectAsState()
    val contextError = ui.contextError
    if (contextError != null) {
        Column { Text(contextError); TextButton(onClick = onBack) { Text("Back") } }
        return
    }
    val state = ui.chat
    val notice = ui.notice ?: ui.scheduled.takeIf { it > 0 }?.let { "$it scheduled task${if (it == 1) "" else "s"}" }
    val projectName = ui.projectName
    val changingSession = ui.changingSession
    val cwd = state.cwd
    var awaitingSubmittedTurn by remember(cwd) { mutableStateOf(false) }
    var previousBottomClearance by remember(cwd) { mutableStateOf(0.dp) }
    val currentCwd by rememberUpdatedState(cwd)
    val composer = ui.composer
    val prompt = composer.prompt
    val attachments = composer.attachments
    val dictation by produceState(DictationState(), composerModel) {
        composerModel.observeDictation { value = it }
    }
    val canSubmit = ui.canSubmit && !dictation.busy
    val activity = LocalActivity.current
    DisposableEffect(composerModel, activity) {
        composerModel.enter()
        onDispose {
            composerModel.leave(discardSession = currentCwd != cwd,
                recreating = activity?.isChangingConfigurations == true)
        }
    }
    val actionScope = rememberCoroutineScope()
    val submit: () -> Unit = {
        if (canSubmit) actionScope.launch { if (composerModel.submit()) awaitingSubmittedTurn = true }
    }
    val chronologicalItems = remember(state.messages) { state.items }
    val precedingScreenshots = remember(chronologicalItems) {
        buildMap {
            var previous: ChatTool? = null
            for ((key, row) in chronologicalItems) {
                previous?.let { put(key, it) }
                (row as? ChatRow.Tools)?.tools?.lastOrNull { it.name == "phone" && it.images.isNotEmpty() }?.let { previous = it }
            }
        }
    }
    val newestKey = chronologicalItems.lastOrNull()?.key
    var previousNewestKey by remember(cwd) { mutableStateOf(newestKey) }
    var historyBoundary by remember(cwd) { mutableStateOf(chronologicalItems.firstOrNull()?.key) }
    val chronologicalTurns = remember(state.messages, historyBoundary) { chatTurns(state, historyBoundary) }
    val newestUserKey = chronologicalTurns.lastOrNull { turn ->
        when (val row = turn.rows.first().row) {
            is ChatRow.Message -> row.role == ChatRole.User
            is ChatRow.Image -> row.role == ChatRole.User
            else -> false
        }
    }?.key
    var previousUserKey by remember(cwd) { mutableStateOf(newestUserKey) }
    var reserveLatestTurn by remember(cwd) { mutableStateOf(false) }
    var submittedPlacement by remember(cwd) { mutableStateOf<SubmittedTurnPlacement?>(null) }
    var measuredMiddleOffset by remember(cwd) { mutableStateOf<Int?>(null) }
    val previousLastIndex = chronologicalItems.indexOfFirst { it.key == previousNewestKey }
    val newUserIndex = chronologicalItems.indexOfFirst { it.key == newestUserKey }
    val submittedTurn = newestUserKey != null && newestUserKey != previousUserKey &&
        (awaitingSubmittedTurn || previousLastIndex in 0..<newUserIndex)
    val reservedKey = newestUserKey.takeIf { submittedTurn || reserveLatestTurn }
    var opening by remember(cwd) { mutableStateOf(true) }
    var openingSpace by remember(cwd) { mutableStateOf(0) }
    var openingStable by remember(cwd) { mutableStateOf(false) }
    val warmingUp = opening && !submittedTurn
    val density = LocalDensity.current
    val items = remember(chronologicalTurns, warmingUp) {
        if (warmingUp) chronologicalTurns.asReversed() else chronologicalTurns
    }
    var currentScroll by remember(cwd) { mutableStateOf(LazyListState()) }
    val scroll = currentScroll
    val newestIndex = chronologicalTurns.lastIndex + if (state.hasOlderMessages) 1 else 0
    val parsedMessages = remember(cwd) { mutableMapOf<String, State.Success>() }
    val measuredMessages = remember(cwd) { mutableStateMapOf<String, Pair<String, Int>>() }
    val newestAssistant = (chronologicalItems.lastOrNull()?.row as? ChatRow.Message)?.takeIf { it.role == ChatRole.Assistant }
    val newestMarkdown = key(cwd, newestKey) {
        newestAssistant?.let { rememberMarkdownState(it.text, retainState = true, immediate = true) }
    }
    val newestMarkdownState = newestMarkdown?.state?.collectAsState()?.value
    var pendingNewestKey by remember(cwd) { mutableStateOf<String?>(null) }
    var historyAnchor by remember(cwd) { mutableStateOf<HistoryViewportAnchor?>(null) }
    val visibleHistoryAnchor = remember(scroll) {
        derivedStateOf {
            scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "history-loading" }?.let { it.key.toString() to it.offset }
        }
    }.value
    val loadOlder: () -> Unit = {
        scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "history-loading" }?.let {
            historyAnchor = HistoryViewportAnchor(it.key.toString(), it.offset, chronologicalTurns.firstOrNull()?.key, state.historyCursor, state.historyError)
        }
        actionScope.launch { composerModel.loadOlder() }
    }
    val loading = state.phase == ChatPhase.Starting && state.messages.isEmpty() || state.loadingHistory
    val openingLayout = if (warmingUp) scroll.layoutInfo else null
    val openingMeasurementsReady = openingLayout != null && openingLayout.visibleItemsInfo.isNotEmpty() &&
        openingLayout.visibleItemsInfo.all { visible ->
            items.getOrNull(visible.index)?.rows?.all { item ->
                val row = item.row as? ChatRow.Message
                row?.role != ChatRole.Assistant || measuredMessages[item.key]?.first == row.text
            } ?: true
        }
    LaunchedEffect(warmingUp, openingLayout?.viewportSize, openingMeasurementsReady) {
        openingStable = false
        if (warmingUp && openingMeasurementsReady) {
            withFrameNanos { }
            withFrameNanos { }
            openingStable = true
        }
    }
    val viewportHeight = remember(scroll) {
        derivedStateOf {
            val layout = scroll.layoutInfo
            layout.viewportSize.height - if (layout.reverseLayout) layout.beforeContentPadding else layout.afterContentPadding
        }
    }.value
    val previousViewportHeight = remember(scroll) { mutableStateOf(0) }
    val previouslyAtBottom = remember(scroll) { mutableStateOf(false) }
    val stickToBottom = !warmingUp && !scroll.canScrollForward
    val newestMeasured = newestAssistant == null ||
        measuredMessages[newestKey]?.first == newestAssistant.text
    val chatShape = RoundedCornerShape(8.dp)
    SideEffect {
        if (historyBoundary == null) historyBoundary = chronologicalItems.firstOrNull()?.key
        if (openingStable && openingMeasurementsReady) {
            val topItem = openingLayout.visibleItemsInfo.last()
            val offset = topItem.offset + topItem.size - openingLayout.viewportEndOffset + openingLayout.afterContentPadding
            openingSpace = (-offset).coerceAtLeast(0)
            currentScroll = LazyListState(openingLayout.totalItemsCount - 1 - topItem.index, offset.coerceAtLeast(0))
            opening = false
        }
        val anchor = historyAnchor
        if (!warmingUp && state.loadingHistory &&
            (anchor == null || anchor.firstKey == chronologicalTurns.firstOrNull()?.key)) {
            visibleHistoryAnchor?.let { (key, offset) ->
                historyAnchor = HistoryViewportAnchor(key, offset, chronologicalTurns.firstOrNull()?.key, state.historyCursor, state.historyError)
            }
        }
        val keys = chronologicalItems.mapTo(mutableSetOf()) { it.key }
        parsedMessages.keys.retainAll(keys)
        measuredMessages.keys.retainAll(keys)
        if (newestKey != null && newestMarkdownState is State.Success) {
            parsedMessages[newestKey] = newestMarkdownState
        }
        if (!warmingUp && reservedKey == null && newestKey != previousNewestKey &&
            newestKey != null && stickToBottom && state.phase == ChatPhase.Ready
        ) {
            pendingNewestKey = newestKey
        }
        val newestPending = newestMeasured && pendingNewestKey != null && pendingNewestKey == newestKey
        val resizedAtBottom = !warmingUp && reservedKey == null && previouslyAtBottom.value && previousViewportHeight.value != 0 &&
            viewportHeight != previousViewportHeight.value
        val tailSize = scroll.layoutInfo.visibleItemsInfo.lastOrNull { it.key == chronologicalTurns.lastOrNull()?.key }?.size ?: 0
        val submittedKey = newestUserKey.takeIf { submittedTurn || submittedPlacement != null }
        submittedPlacement = submittedKey?.let { key ->
            val index = chronologicalTurns.indexOfFirst { it.key == key }
            SubmittedTurnPlacement(key, index + if (state.hasOlderMessages) 1 else 0,
                index == 0 && !state.hasOlderMessages, submittedPlacement?.bubbleHeight.takeUnless { submittedTurn })
        }
        val scrollRequest = when {
            submittedPlacement != null -> null
            newestPending -> newestIndex to tailSize
            resizedAtBottom -> newestIndex to tailSize
            else -> null
        }
        if (submittedTurn) {
            awaitingSubmittedTurn = false
            reserveLatestTurn = true
            opening = false
        }
        scrollRequest?.let { (index, offset) -> scroll.requestScrollToItem(index, offset) }
        if (newestPending || submittedTurn) pendingNewestKey = null
        previousNewestKey = newestKey
        previousUserKey = newestUserKey
        previousViewportHeight.value = viewportHeight
        previouslyAtBottom.value = stickToBottom
    }
    LaunchedEffect(scroll, chronologicalTurns.firstOrNull()?.key, chronologicalTurns.size, state.hasOlderMessages,
        state.loadingHistory, state.historyCursor, state.historyError, historyAnchor) {
        val anchor = historyAnchor ?: return@LaunchedEffect
        if (state.loadingHistory) return@LaunchedEffect
        if (anchor.firstKey != chronologicalTurns.firstOrNull()?.key || !state.hasOlderMessages) {
            val index = chronologicalTurns.indexOfFirst { it.key == anchor.key }
            if (index >= 0) {
                val count = chronologicalTurns.size + if (state.hasOlderMessages) 1 else 0
                snapshotFlow { scroll.layoutInfo.totalItemsCount }.first { it == count }
                scroll.scrollToItem(index + if (state.hasOlderMessages) 1 else 0, -anchor.offset)
            }
            historyAnchor = null
        } else if ((state.historyError != null && state.historyError != anchor.error) || state.historyCursor != anchor.cursor) {
            historyAnchor = null
        }
    }
    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) submittedPlacement = null
        }
    }
    LaunchedEffect(cwd, scroll, submittedPlacement, measuredMiddleOffset) {
        val target = submittedPlacement ?: return@LaunchedEffect
        val middleOffset = measuredMiddleOffset ?: return@LaunchedEffect
        val targetTop = if (target.first) 0 else middleOffset - (target.bubbleHeight ?: 0)
        snapshotFlow { scroll.layoutInfo }.first {
            !it.reverseLayout && it.totalItemsCount > target.index
        }
        val addedSpace = (targetTop - openingSpace).coerceAtLeast(0)
        if (addedSpace > 0) {
            openingSpace += addedSpace
            scroll.requestScrollToItem(scroll.firstVisibleItemIndex, scroll.firstVisibleItemScrollOffset + addedSpace)
            withFrameNanos { }
        }
        scroll.animateScrollToItem(target.index, openingSpace - targetTop)
        val firstItem = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
        val removableSpace = firstItem?.let {
            openingSpace.coerceAtMost((-it.offset).coerceAtLeast(0))
        } ?: openingSpace
        if (removableSpace > 0) {
            openingSpace -= removableSpace
            scroll.requestScrollToItem(target.index, openingSpace - targetTop)
        }
    }
    LaunchedEffect(scroll, warmingUp, state.historyCursor, state.hasOlderMessages, state.loadingHistory, state.historyError, items.size, historyAnchor) {
        if (!warmingUp && state.hasOlderMessages && !state.loadingHistory && state.historyError == null && historyAnchor == null) {
            snapshotFlow {
                scroll.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: Int.MAX_VALUE
            }.first { it <= 5 }
            loadOlder()
        }
    }
    val body = TextStyle(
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
                ChatTopBar(state.activity, state.activityMessage, state.thinkingLevel, projectName ?: "Chat", notice, onBack,
                    state.phase == ChatPhase.Responding, ui.canStop, ui.canClear && !dictation.busy,
                    onStop = composerModel::stop,
                    onClear = composerModel::clearChat)
            },
            composer = {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                ) {
                    state.error?.let { Text(it, modifier = Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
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
                                            TextButton(onClick = { composerModel.removeAttachment(image) }) { Text("Remove") }
                                        }
                                    }
                                }
                            }
                            Box(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                                var editing by remember(composerModel) { mutableStateOf(TextFieldValue(prompt.text, prompt.selection)) }
                                val input = editing.takeIf { it.text == prompt.text && it.selection == prompt.selection }
                                    ?: TextFieldValue(prompt.text, prompt.selection)
                                SideEffect { editing = input }
                                BasicTextField(
                                    value = input,
                                    onValueChange = { value ->
                                        editing = value
                                        composerModel.editPrompt(ChatDraftPrompt(value.text, value.selection))
                                    },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 26.dp, max = 120.dp).onPreviewKeyEvent { event ->
                                        if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isShiftPressed) {
                                            if (event.type == KeyEventType.KeyDown) submit()
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                    textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Default, fontSize = 16.sp, lineHeight = 24.sp),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    enabled = !changingSession && state.phase != ChatPhase.Failed,
                                    maxLines = 5,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                    keyboardActions = KeyboardActions(onSend = { submit() }),
                                    decorationBox = { inner ->
                                        Box {
                                            if (input.text.isEmpty()) Text("Message", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp, fontFamily = FontFamily.Default)
                                            inner()
                                        }
                                    },
                                )
                            }
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                AttachmentPicker(
                                    routeId = ui.routeId,
                                    cwd = cwd,
                                    enabled = !changingSession && state.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) && ui.canAttachImages,
                                    composer = composer,
                                    viewModel = composerModel,
                                    lastClearId = ui.lastClearId,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (state.phase == ChatPhase.Responding) {
                                        TextButton(onClick = { actionScope.launch { if (composerModel.steer()) awaitingSubmittedTurn = true } }, enabled = ui.canSteer && !dictation.busy) { Text("Steer") }
                                    }
                                    DictationButton(
                                        phase = dictation.phase,
                                        enabled = ui.canDictate,
                                        onToggle = composerModel::toggleDictation,
                                        onResumed = composerModel::setDictationResumed,
                                    )
                                    FilledIconButton(onClick = submit, enabled = canSubmit, shape = chatShape, modifier = Modifier.size(36.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            },
        ) { topClearance, measuredBottomClearance ->
            val bottomClearance = if (awaitingSubmittedTurn && !submittedTurn && state.rejectedPrompt == null &&
                state.error == null && state.phase != ChatPhase.Failed) previousBottomClearance else measuredBottomClearance
            SideEffect { previousBottomClearance = bottomClearance }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val turnMinimumHeight = (maxHeight - topClearance - bottomClearance).coerceAtLeast(0.dp)
                val reservedBubbleHeight = submittedPlacement?.bubbleHeight ?: measuredMessages[reservedKey]?.second ?: 0
                val firstTurnReserved = reservedKey == chronologicalTurns.firstOrNull()?.key && !state.hasOlderMessages
                val reservedTurnMinimumHeight = turnMinimumHeight + with(density) {
                    if (firstTurnReserved) 0.dp else (reservedBubbleHeight - (turnMinimumHeight / 2).roundToPx()).coerceAtLeast(0).toDp()
                }
                SideEffect { measuredMiddleOffset = with(density) { (turnMinimumHeight / 2).roundToPx() } }
                if (items.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Start a conversation", style = MaterialTheme.typography.titleLarge)
                            Text("Your messages stay in this conversation.", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                } else {
                    LazyColumn(
                        state = scroll,
                        reverseLayout = warmingUp,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = topClearance + with(density) { openingSpace.toDp() },
                            bottom = bottomClearance,
                        ),
                        verticalArrangement = Arrangement.spacedBy(16.dp, if (warmingUp) Alignment.Bottom else Alignment.Top),
                    ) {
                        if (state.hasOlderMessages && !warmingUp) {
                            item(key = "history-loading") { HistoryStatus(state, loadOlder) }
                        }
                        items(items, key = { it.key }) { turn ->
                            Column(
                                modifier = Modifier.fillMaxWidth().heightIn(min = if (turn.key == reservedKey) reservedTurnMinimumHeight else 0.dp),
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
                                                                submittedPlacement?.takeIf { it.key == item.key && it.bubbleHeight != coordinates.size.height }?.let {
                                                                    submittedPlacement = it.copy(bubbleHeight = coordinates.size.height)
                                                                }
                                                            },
                                                            shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomEnd = 6.dp, bottomStart = 18.dp),
                                                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                                                        ) {
                                                            SelectionContainer {
                                                                Text(row.text.ifEmpty { "..." }, modifier = Modifier.padding(horizontal = 15.dp, vertical = 12.dp), style = body)
                                                            }
                                                        }
                                                    }
                                                } else {
                                                    val content = row.text
                                                    val cachedMarkdown = parsedMessages[item.key]
                                                    val parsedMarkdown = if (item.key == newestKey && newestMarkdownState != null) {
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
                                                                h1 = body.copy(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold),
                                                                h2 = body.copy(fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold),
                                                                h3 = body.copy(fontSize = 18.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
                                                                h4 = body.copy(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
                                                                h5 = body.copy(fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
                                                                h6 = body.copy(fontSize = 14.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
                                                                text = body,
                                                                paragraph = body,
                                                                inlineCode = body,
                                                                code = body.copy(fontFamily = FontFamily.Monospace),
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
                                                    submittedPlacement?.takeIf { row.role == ChatRole.User && it.key == item.key && it.bubbleHeight != coordinates.size.height }?.let {
                                                        submittedPlacement = it.copy(bubbleHeight = coordinates.size.height)
                                                    }
                                                }, backgroundColor = MaterialTheme.colorScheme.background)
                                            }
                                            is ChatRow.Tools -> ToolTimeline(row.tools, precedingScreenshots[item.key])
                                        }
                                    }
                                }
                            }
                        }
                        if (state.hasOlderMessages && warmingUp) {
                            item(key = "history-loading") { HistoryStatus(state, loadOlder) }
                        }

                    }
                }
                LoadingLayer(loading || ui.composer.importingImage, Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance))
            }
        }
    }
}

@Composable
private fun HistoryStatus(state: ChatState, onLoadOlder: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (state.historyError != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(state.historyError, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onLoadOlder) { Text("Retry") }
            }
        }
    }
}



@Composable
private fun ChatBody(
    modifier: Modifier,
    topBar: @Composable () -> Unit,
    composer: @Composable () -> Unit,
    history: @Composable (Dp, Dp) -> Unit,
) {
    SubcomposeLayout(modifier) { constraints ->
        val header = subcompose("top-bar", topBar).single().measure(constraints.copy(minHeight = 0))
        val input = subcompose("composer", composer).single().measure(constraints.copy(minHeight = 0))
        val content = subcompose("history") {
            history(header.height.toDp() + 16.dp, input.height.toDp() + 16.dp)
        }.single().measure(constraints)
        layout(constraints.maxWidth, constraints.maxHeight) {
            content.placeRelative(0, 0)
            header.placeRelative(0, 0)
            input.placeRelative(0, constraints.maxHeight - input.height)
        }
    }
}
