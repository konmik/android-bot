package com.zoffl.mybot.ui.chat

import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRow
import com.zoffl.mybot.chat.ChatRole
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.markdownAnimations
import com.mikepenz.markdown.model.rememberMarkdownState
import com.mikepenz.markdown.model.State
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ModelRef
import com.zoffl.mybot.ui.settings.ModelPicker

@Composable
fun ChatScreen(
    state: ChatState,
    onSend: (String) -> Unit,
    onBack: () -> Unit = {},
    notice: String? = null,
    projectName: String? = null,
    sessionId: String? = null,
    onClear: () -> Unit = {},
    changingProject: Boolean = false,
    appName: String = "Assistant",
    onDeviceControlSettings: () -> Unit = {},
    onLoadOlder: () -> Unit = {},
    onSendImages: ((String, List<ChatImage>) -> Boolean)? = null,
    loadProviders: suspend () -> ProviderCatalog = { ProviderCatalog() },
    onSelectModel: suspend (ModelRef) -> Unit = {},
) {
    val draftSessionId = sessionId ?: state.sessionId
    var modelCatalog by remember(draftSessionId) { mutableStateOf<ProviderCatalog?>(null) }
    var modelError by remember(draftSessionId) { mutableStateOf<String?>(null) }
    var loadingModels by remember(draftSessionId) { mutableStateOf(false) }
    val modelScope = rememberCoroutineScope()
    var awaitingSubmittedTurn by remember(draftSessionId) { mutableStateOf(false) }
    var prompt by rememberSaveable(draftSessionId) { mutableStateOf("") }
    var attachments by rememberSaveable(draftSessionId, stateSaver = listSaver(
        save = { images: List<ChatImage> -> images.flatMap { listOf(it.path, it.mimeType) } },
        restore = { values -> values.chunked(2).map { ChatImage(it[0], it[1]) } },
    )) { mutableStateOf(emptyList()) }
    var importingImage by remember(draftSessionId) { mutableStateOf(false) }
    LaunchedEffect(draftSessionId, state.rejectedPrompt) {
        state.rejectedPrompt?.let { rejected ->
            if (prompt.isEmpty() && attachments.isEmpty()) {
                prompt = rejected.text
                attachments = rejected.images
            }
        }
    }
    val submit = {
        if (!changingProject && !importingImage && state.phase == ChatPhase.Ready && !state.selectingModel && (prompt.isNotBlank() || attachments.isNotEmpty())) {
            val sent = onSendImages?.invoke(prompt, attachments) ?: run { onSend(prompt); true }
            if (sent) {
                awaitingSubmittedTurn = true
                prompt = ""
                attachments = emptyList()
            }
        }
    }
    modelCatalog?.let { catalog -> ModelPicker(catalog.models, state.model,
        onDismiss = { modelCatalog = null },
        onSelect = { model ->
            modelCatalog = null
            modelScope.launch {
                try { onSelectModel(model) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { modelError = error.message ?: "Could not select the model." }
            }
        },
    ) }
    val chronologicalItems = remember(state.messages) { state.items }
    val newestKey = chronologicalItems.lastOrNull()?.key
    var previousNewestKey by remember(draftSessionId) { mutableStateOf(newestKey) }
    var historyBoundary by remember(draftSessionId) { mutableStateOf(chronologicalItems.firstOrNull()?.key) }
    val chronologicalTurns = remember(state.messages, historyBoundary) { chatTurns(state, historyBoundary) }
    val newestUserKey = chronologicalTurns.lastOrNull { turn ->
        when (val row = turn.rows.first().row) {
            is ChatRow.Message -> row.role == ChatRole.User
            is ChatRow.Image -> row.role == ChatRole.User
            else -> false
        }
    }?.key
    var previousUserKey by remember(draftSessionId) { mutableStateOf(newestUserKey) }
    var reservedTurnKey by remember(draftSessionId) { mutableStateOf<String?>(null) }
    var pendingSubmittedTurn by remember(draftSessionId) { mutableStateOf<Pair<String, Int>?>(null) }
    val previousLastIndex = chronologicalItems.indexOfFirst { it.key == previousNewestKey }
    val newUserIndex = chronologicalItems.indexOfFirst { it.key == newestUserKey }
    val submittedTurn = newestUserKey != null && newestUserKey != previousUserKey &&
        (awaitingSubmittedTurn || previousLastIndex >= 0 && newUserIndex > previousLastIndex)
    val reservedKey = if (submittedTurn) newestUserKey else reservedTurnKey
    var opening by remember(draftSessionId) { mutableStateOf(true) }
    var openingSpace by remember(draftSessionId) { mutableStateOf(0) }
    var openingStable by remember(draftSessionId) { mutableStateOf(false) }
    val warmingUp = opening && !submittedTurn
    val density = LocalDensity.current
    val items = remember(chronologicalTurns, warmingUp) {
        if (warmingUp) chronologicalTurns.asReversed() else chronologicalTurns
    }
    var scroll by remember(draftSessionId) { mutableStateOf(LazyListState()) }
    val newestIndex = chronologicalTurns.lastIndex + if (state.hasOlderMessages) 1 else 0
    val parsedMessages = remember(draftSessionId) { mutableMapOf<String, State.Success>() }
    val measuredMessages = remember(draftSessionId) { mutableStateMapOf<String, Pair<String, Int>>() }
    val newestAssistant = (chronologicalItems.lastOrNull()?.row as? ChatRow.Message)?.takeIf { it.role == ChatRole.Assistant }
    val newestMarkdown = key(draftSessionId, newestKey) {
        newestAssistant?.let { rememberMarkdownState(it.text.ifEmpty { "\u2026" }, retainState = true) }
    }
    val newestMarkdownState = newestMarkdown?.state?.collectAsState()?.value
    var pendingNewestKey by remember(draftSessionId) { mutableStateOf<String?>(null) }
    val previousFirstKey = remember(draftSessionId) { mutableStateOf(chronologicalTurns.firstOrNull()?.key) }
    val previousAnchor = remember(draftSessionId) { mutableStateOf<Pair<String, Int>?>(null) }
    val visibleAnchor = remember(scroll) {
        derivedStateOf {
            scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "history-loading" }?.let { it.key.toString() to it.offset }
        }
    }.value
    var historyReady by remember(draftSessionId) { mutableStateOf(false) }
    val initialMarkdownLoading = !historyReady && newestMarkdown != null &&
        newestMarkdownState !is State.Success && newestMarkdownState !is State.Error
    val loading = state.phase == ChatPhase.Starting || initialMarkdownLoading || state.loadingHistory
    val openingLayout = if (warmingUp) scroll.layoutInfo else null
    val openingMeasurementsReady = openingLayout != null && openingLayout.visibleItemsInfo.isNotEmpty() &&
        openingLayout.visibleItemsInfo.all { visible ->
            items.getOrNull(visible.index)?.rows?.all { item ->
                val row = item.row as? ChatRow.Message
                row?.role != ChatRole.Assistant || measuredMessages[item.key]?.first == row.text.ifEmpty { "\u2026" }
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
        measuredMessages[newestKey]?.first == newestAssistant.text.ifEmpty { "\u2026" }
    val chatShape = RoundedCornerShape(8.dp)
    SideEffect {
        if (historyBoundary == null) historyBoundary = chronologicalItems.firstOrNull()?.key
        if (openingStable && openingMeasurementsReady && openingLayout != null) {
            val topItem = openingLayout.visibleItemsInfo.last()
            val offset = topItem.offset + topItem.size - openingLayout.viewportEndOffset + openingLayout.afterContentPadding
            openingSpace = (-offset).coerceAtLeast(0)
            scroll = LazyListState(openingLayout.totalItemsCount - 1 - topItem.index, offset.coerceAtLeast(0))
            opening = false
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
        val historyAnchor = if (!warmingUp && previousFirstKey.value != chronologicalTurns.firstOrNull()?.key) {
            previousAnchor.value?.let { (key, offset) ->
                val index = chronologicalTurns.indexOfFirst { it.key == key }
                if (index >= 0) index + (if (state.hasOlderMessages) 1 else 0) to -offset else null
            }
        } else null
        val resizedAtBottom = !warmingUp && reservedKey == null && previouslyAtBottom.value && previousViewportHeight.value != 0 &&
            viewportHeight != previousViewportHeight.value
        val tailSize = scroll.layoutInfo.visibleItemsInfo.lastOrNull { it.key == chronologicalTurns.lastOrNull()?.key }?.size ?: 0
        val submittedKey = if (submittedTurn) newestUserKey else pendingSubmittedTurn?.first
        pendingSubmittedTurn = submittedKey?.let { key ->
            val index = chronologicalTurns.indexOfFirst { it.key == key }
            if (index >= 0) key to (index + if (state.hasOlderMessages) 1 else 0) else null
        }
        val scrollRequest = when {
            pendingSubmittedTurn != null -> null
            historyAnchor != null -> historyAnchor
            newestPending -> newestIndex to tailSize
            resizedAtBottom -> newestIndex to tailSize
            else -> null
        }
        if (submittedTurn) {
            awaitingSubmittedTurn = false
            reservedTurnKey = newestUserKey
            opening = false
        }
        scrollRequest?.let { (index, offset) -> scroll.requestScrollToItem(index, offset) }
        if (newestPending || submittedTurn) pendingNewestKey = null
        previousNewestKey = newestKey
        previousUserKey = newestUserKey
        previousFirstKey.value = chronologicalTurns.firstOrNull()?.key
        previousAnchor.value = visibleAnchor
        previousViewportHeight.value = viewportHeight
        previouslyAtBottom.value = stickToBottom
    }
    val submittedTarget = pendingSubmittedTurn
    LaunchedEffect(draftSessionId, scroll, submittedTarget) {
        val target = submittedTarget ?: return@LaunchedEffect
        val scrollIndex = target.second
        try {
            val layout = snapshotFlow { scroll.layoutInfo }.first {
                !it.reverseLayout && it.totalItemsCount > scrollIndex
            }
            val middleOffset = ((layout.viewportSize.height - layout.beforeContentPadding -
                layout.afterContentPadding + openingSpace) / 2).coerceAtLeast(0)
            val addedSpace = (middleOffset - openingSpace).coerceAtLeast(0)
            if (addedSpace > 0) {
                openingSpace += addedSpace
                scroll.requestScrollToItem(scroll.firstVisibleItemIndex, scroll.firstVisibleItemScrollOffset + addedSpace)
                withFrameNanos { }
            }
            scroll.animateScrollToItem(scrollIndex, openingSpace - middleOffset)
            val firstItem = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
            val removableSpace = firstItem?.let {
                openingSpace.coerceAtMost((-it.offset).coerceAtLeast(0))
            } ?: openingSpace
            if (removableSpace > 0) {
                openingSpace -= removableSpace
                scroll.requestScrollToItem(scrollIndex, openingSpace - middleOffset)
            }
        } finally {
            if (pendingSubmittedTurn == target) pendingSubmittedTurn = null
        }
    }
    LaunchedEffect(scroll, items.isNotEmpty(), newestMarkdownState) {
        if (items.isNotEmpty() && (newestMarkdown == null || newestMarkdownState is State.Success || newestMarkdownState is State.Error)) {
            historyReady = true
        }
    }
    LaunchedEffect(scroll, warmingUp, state.historyCursor, state.hasOlderMessages, state.loadingHistory, state.historyError, items.size) {
        if (!warmingUp && state.hasOlderMessages && !state.loadingHistory && state.historyError == null) {
            snapshotFlow {
                scroll.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: Int.MAX_VALUE
            }.first { it <= 5 }
            onLoadOlder()
        }
    }
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        val body = TextStyle(
            color = MaterialTheme.colorScheme.onSurface,
            fontFamily = FontFamily.Default,
            fontWeight = FontWeight.Normal,
            fontSize = 14.sp,
            lineHeight = 23.sp,
        )
        Scaffold(
            modifier = Modifier.imePadding(),
            contentWindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
        ) { insets ->
            ChatBody(
                modifier = Modifier.fillMaxSize().padding(insets),
                topBar = {
                    Column {
                        ChatTopBar(state.activity, state.thinkingLevel, projectName ?: "Chat", notice, onBack, onClear, changingProject, loading)
                        Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                loadingModels = true
                                modelError = null
                                modelScope.launch {
                                    try { modelCatalog = loadProviders() }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (error: Exception) { modelError = error.message ?: "Could not load models." }
                                    finally { loadingModels = false }
                                }
                            }, enabled = state.phase == ChatPhase.Ready && !state.agentBusy && !state.selectingModel && !loadingModels && !changingProject) { Text("Model") }
                            state.model?.let { Text("${it.modelId} / ${it.provider}", style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.weight(1f)) }
                        }
                        modelError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 20.dp)) }
                    }
                },
                composer = {
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        state.error?.let { Text(it, modifier = Modifier.padding(bottom = 8.dp), color = MaterialTheme.colorScheme.error) }
                        if (state.requiresDeviceControlAccess) {
                            Snackbar(
                                modifier = Modifier.padding(bottom = 8.dp),
                                action = {
                                    TextButton(onClick = onDeviceControlSettings) { Text("Android debugging") }
                                },
                            ) { Text("Device control needs an Android debugging connection.") }
                        }
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = chatShape,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                        ) {
                            Column(Modifier.fillMaxWidth().padding(start = 10.dp, top = 4.dp, end = 8.dp, bottom = 8.dp)) {
                                if (attachments.isNotEmpty()) {
                                    androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(attachments, key = { it.path }) { image ->
                                            Column {
                                                ChatImagePreview(image, Modifier.size(96.dp))
                                                TextButton(onClick = { attachments = attachments.filterNot { it.path == image.path } }) { Text("Remove") }
                                            }
                                        }
                                    }
                                }
                                Box(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                                    BasicTextField(
                                        value = prompt,
                                        onValueChange = { prompt = it },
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
                                        enabled = !changingProject && state.phase != ChatPhase.Failed,
                                        maxLines = 5,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                                        keyboardActions = KeyboardActions(onSend = { submit() }),
                                        decorationBox = { inner ->
                                            Box {
                                                if (prompt.isEmpty()) Text("Message", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp, fontFamily = FontFamily.Default)
                                                inner()
                                            }
                                        },
                                    )
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    AttachmentPicker(sessionId ?: state.sessionId, !changingProject && state.phase == ChatPhase.Ready && onSendImages != null, onImage = { attachments = attachments + it }, onBusy = { importingImage = it })
                                    FilledIconButton(onClick = submit, enabled = !changingProject && !importingImage && state.phase == ChatPhase.Ready && !state.selectingModel && (prompt.isNotBlank() || attachments.isNotEmpty()), shape = chatShape, modifier = Modifier.size(36.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                },
            ) { topClearance, bottomClearance ->
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val turnMinimumHeight = (maxHeight - topClearance - bottomClearance).coerceAtLeast(0.dp)
                    if (items.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("Start a conversation", style = MaterialTheme.typography.titleLarge)
                                Text("Your messages stay in this conversation.", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    } else if (initialMarkdownLoading) {
                        Box(Modifier.fillMaxSize().padding(top = topClearance, bottom = bottomClearance))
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
                                item(key = "history-loading") { HistoryStatus(state, onLoadOlder) }
                            }
                            items(items, key = { it.key }) { turn ->
                                Column(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = if (turn.key == reservedKey) turnMinimumHeight else 0.dp),
                                    verticalArrangement = Arrangement.spacedBy(16.dp),
                                ) {
                                    turn.rows.forEach { item ->
                                        key(item.key) {
                                            when (val row = item.row) {
                                                is ChatRow.Message -> {
                                                    if (row.role == ChatRole.User) {
                                                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                                                            Surface(
                                                                modifier = Modifier.padding(start = 36.dp),
                                                                shape = chatShape,
                                                                color = MaterialTheme.colorScheme.primaryContainer,
                                                            ) {
                                                                SelectionContainer {
                                                                    Text(row.text.ifEmpty { "…" }, modifier = Modifier.padding(14.dp), style = body)
                                                                }
                                                            }
                                                        }
                                                    } else {
                                                        val content = row.text.ifEmpty { "\u2026" }
                                                        val cachedMarkdown = parsedMessages[item.key]
                                                        val parsedMarkdown = if (item.key == newestKey && newestMarkdownState != null) {
                                                            newestMarkdownState
                                                        } else if (cachedMarkdown?.content == content) {
                                                            cachedMarkdown
                                                        } else {
                                                            rememberMarkdownState(content, retainState = true).state.collectAsState().value
                                                        }
                                                        val displayedMarkdown = if (parsedMarkdown is State.Loading && cachedMarkdown != null) cachedMarkdown else parsedMarkdown
                                                        SideEffect {
                                                            if (parsedMarkdown is State.Success) parsedMessages[item.key] = parsedMarkdown
                                                        }
                                                        SelectionContainer {
                                                            Markdown(
                                                                state = displayedMarkdown,
                                                                animations = markdownAnimations(animateTextSize = { this }),
                                                                dimens = markdownDimens(codeBackgroundCornerSize = 0.dp),
                                                                typography = markdownTypography(
                                                                    h1 = MaterialTheme.typography.displayLarge.copy(fontSize = 28.sp, lineHeight = 36.sp),
                                                                    h2 = MaterialTheme.typography.displayMedium.copy(fontSize = 24.sp, lineHeight = 32.sp),
                                                                    h3 = MaterialTheme.typography.displaySmall.copy(fontSize = 22.sp, lineHeight = 28.sp),
                                                                    h4 = MaterialTheme.typography.headlineMedium.copy(fontSize = 20.sp, lineHeight = 26.sp),
                                                                    h5 = MaterialTheme.typography.headlineSmall.copy(fontSize = 18.sp, lineHeight = 24.sp),
                                                                    h6 = MaterialTheme.typography.titleLarge.copy(fontSize = 16.sp, lineHeight = 22.sp),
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
                                                    ChatImagePreview(row.image, Modifier.heightIn(max = 240.dp))
                                                }
                                                is ChatRow.Tools -> Text("Tool [${row.count}]", style = body, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                        }
                                    }
                                }
                            }
                            if (state.hasOlderMessages && warmingUp) {
                                item(key = "history-loading") { HistoryStatus(state, onLoadOlder) }
                            }

                        }
                    }
                }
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
