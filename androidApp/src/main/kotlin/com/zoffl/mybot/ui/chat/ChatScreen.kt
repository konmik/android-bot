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
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import com.zoffl.mybot.ui.components.LoadingLayer
import com.zoffl.mybot.ui.components.ContentReloadProgress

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
                LoadingLayer(current.opening, Modifier.fillMaxWidth().align(Alignment.TopCenter))
            }
        }
    }
}

private fun decodeImages(encoded: List<String>): List<ChatImage> =
    encoded.chunked(2).filter { it.size == 2 }.map { ChatImage(it[0], it[1]) }

private fun encodeImages(images: List<ChatImage>): List<String> =
    images.flatMap { listOf(it.path, it.mimeType) }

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
            val submittedPrompt = submittedText?.let { ChatPrompt(it, decodeImages(submittedAttachments)) }
            val accepts = submittedPrompt == null || (!editedAfterSubmit && submittedPrompt == rejected)
            if (accepts && draftText.isEmpty() && savedAttachments.isEmpty()) {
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

    val transcript = (composer.dictation as? DictationState.Idle)?.transcript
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

    val hasDraftContent = draftText.isNotBlank() || attachments.isNotEmpty()
    val sendEnabled = composer.sendEnabled && !sending && !clearing && !isImporting && hasDraftContent
    val steerEnabled = composer.steerEnabled && !steering && !clearing && !isImporting && hasDraftContent
    val stopEnabled = topBar.stopEnabled && !stopping
    val clearEnabled = topBar.clearEnabled && !clearing && !sending && !steering && !isImporting
    val attachEnabled = composer.attachEnabled && !sending && !steering && !clearing && !stopping && !isImporting
    val dictationEnabled = composer.dictationEnabled && !clearing

    fun clearDraft() {
        draftText = ""
        savedAttachments = emptyList()
        selectionStart = 0
        selectionEnd = 0
        composition = null
        draftRevision++
    }

    fun submitDraft(isSteer: Boolean) {
        if (if (isSteer) !steerEnabled else !sendEnabled) return
        val prompt = ChatPrompt(draftText, attachments)
        val revision = draftRevision
        if (isSteer) steering = true else sending = true
        requestError = null
        submittedText = prompt.text
        submittedAttachments = encodeImages(prompt.images)
        editedAfterSubmit = false
        actionScope.launch {
            try {
                when (val result = if (isSteer) chatModel.steer(prompt) else chatModel.send(prompt)) {
                    is Result.Success -> {
                        if (draftRevision == revision) clearDraft()
                        awaitingSubmittedTurn = true
                    }
                    is Result.Failure -> requestError = result.error
                }
            } finally {
                if (isSteer) steering = false else sending = false
            }
        }
    }

    fun startImport(import: suspend () -> Result<ChatImage, String>) {
        val generation = ++importGeneration
        isImporting = true
        attachmentError = null
        actionScope.launch {
            try {
                when (val result = import()) {
                    is Result.Success -> if (importGeneration == generation) {
                        savedAttachments = encodeImages(decodeImages(savedAttachments) + result.value)
                        draftRevision++
                        editedAfterSubmit = true
                    }
                    is Result.Failure -> if (importGeneration == generation) {
                        attachmentError = result.error
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (importGeneration == generation) {
                    attachmentError = failure.message ?: "Could not attach the image."
                }
            } finally {
                if (importGeneration == generation) isImporting = false
            }
        }
    }

    ChatConversationLayout(
        history = history,
        awaitingSubmittedTurn = awaitingSubmittedTurn,
        hasError = composer.chatError != null || requestError != null,
        onSubmittedTurnShown = { awaitingSubmittedTurn = false },
        onRequestOlderMessages = chatModel::loadOlder,
        topBar = {
            ChatTopBar(
                state = topBar,
                virtualScreenPreview = state.virtualScreenPreview,
                stopEnabled = stopEnabled,
                clearEnabled = clearEnabled,
                requestError = requestError,
                onBack = onBack,
                onTogglePreview = chatModel::toggleVirtualScreenPreview,
                onAttachPreviewSurface = chatModel::attachVirtualScreenSurface,
                onDetachPreviewSurface = chatModel::detachVirtualScreenSurface,
                onStop = {
                    if (!stopEnabled) return@ChatTopBar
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
                    if (!clearEnabled) return@ChatTopBar
                    clearing = true
                    requestError = null
                    val revision = draftRevision
                    actionScope.launch {
                        try {
                            when (val result = chatModel.clearChat()) {
                                is Result.Success -> {
                                    if (draftRevision == revision) clearDraft()
                                    editedAfterSubmit = true
                                    clearGeneration++
                                    importGeneration++
                                    attachmentError = null
                                    awaitingImagePicker = false
                                    val staleCaptureId = pendingCaptureId
                                    pendingCaptureId = null
                                    if (staleCaptureId != null) {
                                        withContext(NonCancellable) { chatModel.discardCameraCapture(staleCaptureId) }
                                    }
                                }
                                is Result.Failure -> requestError = result.error
                            }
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
                sendEnabled = sendEnabled,
                steerEnabled = steerEnabled,
                dictationEnabled = dictationEnabled,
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
                    enabled = attachEnabled,
                    error = attachmentError,
                    getClearGeneration = { clearGeneration },
                    getAwaitingImagePicker = { awaitingImagePicker },
                    onAwaitingImagePickerChange = { awaitingImagePicker = it },
                    getPendingCaptureId = { pendingCaptureId },
                    onPendingCaptureIdChange = { pendingCaptureId = it },
                    onCreateCameraCapture = chatModel::createCameraCapture,
                    onReleaseCameraCapture = chatModel::releaseCameraCapture,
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
        if (useReverseHistoryLayout && initialRowMeasurementsReady) {
            withFrameNanos { }
            withFrameNanos { }
            initialLayoutSettled = true
        }
    }
    LaunchedEffect(cwd, chronologicalRows) {
        val activeKeys = chronologicalRows.mapTo(HashSet(chronologicalRows.size)) { it.item.key }
        parsedMessages.keys.retainAll(activeKeys)
        measuredMessages.keys.retainAll(activeKeys)
        reservedRowHeights.keys.retainAll(activeKeys)
        val pending = chronologicalRows.asReversed().mapNotNull { entry ->
            val row = entry.item.row as? ChatTimelineRow.Message
            if (row?.role == ChatRole.Assistant && parsedMessages[entry.item.key]?.content != row.text) {
                entry.item.key to row.text
            } else null
        }
        if (pending.isNotEmpty()) {
            val flavour = GFMFlavourDescriptor()
            for ((key, text) in pending) {
                currentCoroutineContext().ensureActive()
                if (parsedMessages[key]?.content == text) continue
                val parsed = withContext(Dispatchers.Default) {
                    val parseContext = currentCoroutineContext()
                    val parser = MarkdownParser(flavour, cancellationToken = CancellationToken { parseContext.ensureActive() })
                    val result = parseMarkdown(text, flavour = flavour, parser = parser)
                    parseContext.ensureActive()
                    result as? State.Success
                }
                currentCoroutineContext().ensureActive()
                val stillCurrent = latestRows.any {
                    it.item.key == key && (it.item.row as? ChatTimelineRow.Message)?.text == text
                }
                if (parsed != null && stillCurrent && parsedMessages[key]?.content != text) {
                    parsedMessages[key] = parsed
                }
            }
        }
    }
    val viewportHeight = remember(historyListState) {
        derivedStateOf {
            val layout = historyListState.layoutInfo
            layout.viewportSize.height - if (layout.reverseLayout) layout.beforeContentPadding else layout.afterContentPadding
        }
    }.value
    LaunchedEffect(historyListState, useReverseHistoryLayout, lastRowListIndex) {
        snapshotFlow {
            val layout = historyListState.layoutInfo
            val currentViewportHeight = layout.viewportSize.height -
                if (layout.reverseLayout) layout.beforeContentPadding else layout.afterContentPadding
            val atTail = if (layout.reverseLayout) {
                !historyListState.canScrollBackward
            } else {
                val lastVisible = layout.visibleItemsInfo.lastOrNull()
                !historyListState.canScrollForward ||
                    (lastVisible?.index == lastRowListIndex &&
                        lastVisible.offset + lastVisible.size <= layout.viewportEndOffset - layout.afterContentPadding)
            }
            val atRestAtBottom = !layout.reverseLayout && !historyListState.canScrollForward && !historyListState.isScrollInProgress
            Triple(currentViewportHeight, atTail, atRestAtBottom)
        }.distinctUntilChanged().collect { (currentViewportHeight, atTail, atRestAtBottom) ->
            val current = scrollStateRef.value ?: ChatScrollState()
            val updatedAtTail = if (currentViewportHeight > 0 && currentViewportHeight == current.previousViewportHeight) {
                atTail
            } else current.previouslyAtTail
            val updatedFollowing = if (atRestAtBottom) true else current.followingReplies
            scrollStateRef.value = current.copy(
                previouslyAtTail = updatedAtTail,
                followingReplies = updatedFollowing,
            )
        }
    }
    LaunchedEffect(historyListState, useReverseHistoryLayout, history.loadingHistory, firstLoadedItemKey, history.pageRevision, history.historyError) {
        if (!useReverseHistoryLayout && history.loadingHistory) {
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
        rowKeyAwaitingScroll != newestRowKey ||
        measuredMessages[newestRowKey]?.first == newestAssistant.text
    val switchFromInitialLayout = initialLayoutSettled && initialRowMeasurementsReady
    SideEffect {
        if (switchFromInitialLayout) {
            val layout = initialReverseLayout
            val topItem = layout.visibleItemsInfo.last()
            val offset = topItem.offset + topItem.size - layout.viewportEndOffset + layout.afterContentPadding
            extraTopPaddingPx = (-offset).coerceAtLeast(0)
            activeHistoryListState = LazyListState(layout.totalItemsCount - 1 - topItem.index, offset.coerceAtLeast(0))
            positioningInitialHistory = false
        }
        if (newestRowKey != null && newestMarkdownState is State.Success && newestMarkdownState.content == newestAssistant?.text) {
            parsedMessages[newestRowKey] = newestMarkdownState
        }
        val currentScroll = scrollStateRef.value ?: ChatScrollState()
        val layout = historyListState.layoutInfo
        val stickToBottomNow = !useReverseHistoryLayout && !historyListState.canScrollForward
        val lastVisible = layout.visibleItemsInfo.lastOrNull()
        val tailInViewNow = !layout.reverseLayout && lastVisible?.index == lastRowListIndex &&
            lastVisible.offset + lastVisible.size <= layout.viewportEndOffset - layout.afterContentPadding
        val nextFollowing = if (hasNewSubmittedTurn || (stickToBottomNow && !historyListState.isScrollInProgress)) {
            true
        } else currentScroll.followingReplies
        if (replyToReveal != completedReply) replyToReveal = null
        if (completionId != observedCompletionId) {
            observedCompletionId = completionId
            if (!useReverseHistoryLayout) {
                replyToReveal = completedReply
                if (completedReply != null) rowKeyAwaitingScroll = null
            }
        }
        if (replyToReveal == null && !newestIsCompletedReply && !useReverseHistoryLayout && reservedTurnKey == null &&
            newestRowKey != previousNewestRowKey && newestRowKey != null && stickToBottomNow && !history.isStarting
        ) {
            rowKeyAwaitingScroll = newestRowKey
        }
        val canScrollToNewestRow = newestAssistantMessageMeasured && rowKeyAwaitingScroll != null && rowKeyAwaitingScroll == newestRowKey
        val resizedAtBottom = !useReverseHistoryLayout && reservedTurnKey == null && currentScroll.previouslyAtTail &&
            viewportHeight > 0 && currentScroll.previousViewportHeight != 0 && viewportHeight != currentScroll.previousViewportHeight
        val tailSize = layout.visibleItemsInfo.lastOrNull { it.key == newestRowKey }?.size ?: 0
        val turnKeyToPlace = newestUserTurnKey.takeIf { hasNewSubmittedTurn || submittedPlacement != null }
        submittedPlacement = turnKeyToPlace?.let { key ->
            val index = chronologicalRows.indexOfFirst { it.item.key == key }
            SubmittedTurnPlacement(
                key,
                index + if (history.hasOlderMessages) 1 else 0,
                index == 0 && !history.hasOlderMessages,
                submittedPlacement?.bubbleHeight.takeUnless { hasNewSubmittedTurn },
            )
        }
        val scrollRequest = when {
            submittedPlacement != null || replyToReveal != null -> null
            canScrollToNewestRow -> lastRowListIndex to tailSize
            resizedAtBottom -> {
                val usableEndOffset = layout.viewportEndOffset - layout.afterContentPadding
                lastRowListIndex to (tailSize - usableEndOffset.coerceAtMost(0))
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
        scrollStateRef.value = if (viewportHeight > 0) {
            currentScroll.copy(
                previouslyAtTail = if (useReverseHistoryLayout) !historyListState.canScrollBackward
                    else stickToBottomNow || tailInViewNow || (resizedAtBottom && scrollRequest != null),
                followingReplies = nextFollowing,
                previousViewportHeight = viewportHeight,
            )
        } else {
            currentScroll.copy(followingReplies = nextFollowing)
        }
    }
    LaunchedEffect(historyListState) {
        historyListState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                submittedPlacement = null
                val current = scrollStateRef.value ?: ChatScrollState()
                scrollStateRef.value = current.copy(followingReplies = false)
            }
        }
    }
    LaunchedEffect(cwd, historyListState, useReverseHistoryLayout) {
        if (useReverseHistoryLayout) return@LaunchedEffect
        while (true) {
            snapshotFlow {
                val current = latestHistory
                if (current.hasOlderMessages && !current.loadingHistory && current.historyError == null && historyAnchor == null) {
                    historyListState.layoutInfo.visibleItemsInfo.firstOrNull()?.index ?: Int.MAX_VALUE
                } else Int.MAX_VALUE
            }.first { it <= 5 }
            val current = latestHistory
            val anchor = historyListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key != "history-loading" }?.let {
                HistoryViewportAnchor(
                    it.key.toString(),
                    it.offset,
                    latestRows.firstOrNull()?.item?.key,
                    current.pageRevision,
                    current.historyError,
                )
            }
            historyAnchor = anchor
            try {
                val result = onRequestOlderMessages()
                val after = latestHistory
                if (result is Result.Failure && anchor != null && historyAnchor == anchor &&
                    !after.loadingHistory &&
                    after.historyError == anchor.previousHistoryError &&
                    after.pageRevision == anchor.previousPageRevision
                ) {
                    historyAnchor = null
                }
            } catch (cancelled: CancellationException) {
                if (anchor != null && historyAnchor == anchor && !latestHistory.loadingHistory) {
                    historyAnchor = null
                }
                throw cancelled
            }
            if (anchor != null) {
                snapshotFlow { historyAnchor != anchor }.first { it }
            }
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
                settledSubmission = null
                val targetTop = if (target.isFirstTurn) 0 else measuredMiddleOffset - (target.bubbleHeight ?: 0)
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
                settledSubmission = target to measuredMiddleOffset
            }
            LaunchedEffect(historyListState, firstLoadedItemKey, chronologicalRows.size, history.hasOlderMessages,
                history.loadingHistory, history.pageRevision, history.historyError, historyAnchor, showReservedSpacer) {
                val anchor = historyAnchor ?: return@LaunchedEffect
                if (history.loadingHistory) return@LaunchedEffect
                if (anchor.firstLoadedItemKey != firstLoadedItemKey || !history.hasOlderMessages) {
                    val index = chronologicalRows.indexOfFirst { it.item.key == anchor.visibleItemKey }
                    if (index >= 0) {
                        snapshotFlow { historyListState.layoutInfo.totalItemsCount }.first { it == expectedItemCount }
                        historyListState.scrollToItem(index + if (history.hasOlderMessages) 1 else 0, -anchor.viewportOffset)
                    }
                    historyAnchor = null
                } else if ((history.historyError != null && history.historyError != anchor.previousHistoryError) || history.pageRevision != anchor.previousPageRevision) {
                    historyAnchor = null
                }
            }
            LaunchedEffect(historyListState, pendingReply, topClearance, measuredBottomClearance, expectedItemCount, history.loadingHistory) {
                val reply = pendingReply ?: return@LaunchedEffect
                if (history.loadingHistory) return@LaunchedEffect
                val scroll = snapshotFlow {
                    if (historyAnchor != null || historyListState.isScrollInProgress) return@snapshotFlow null
                    val submission = submittedPlacement
                    if (submission != null && settledSubmission != (submission to measuredMiddleOffset)) return@snapshotFlow null
                    val layout = historyListState.layoutInfo
                    if (layout.reverseLayout || layout.totalItemsCount != expectedItemCount) return@snapshotFlow null
                    val followingReplies = scrollStateRef.value?.followingReplies ?: true
                    val visibleReplyItems = layout.visibleItemsInfo.filter { it.key in revealRowKeys }
                    if (visibleReplyItems.isEmpty()) {
                        val turnVisible = layout.visibleItemsInfo.any { it.key in latestTurnRowKeys }
                        if (!turnVisible || !followingReplies) return@snapshotFlow 0
                        return@snapshotFlow Int.MAX_VALUE
                    }
                    val allVisibleSettled = visibleReplyItems.all { visible ->
                        val rowItem = reply.rows.firstOrNull { it.key == visible.key } ?: return@all true
                        val expected = when (val row = rowItem.row) {
                            is ChatTimelineRow.Message -> row.text
                            is ChatTimelineRow.Image -> row.image.path
                            is ChatTimelineRow.Tools -> null
                        }
                        expected == null || settledReplyRows[rowItem.key] == expected
                    }
                    if (!allVisibleSettled) return@snapshotFlow null
                    val top = visibleReplyItems.minOf { it.offset }
                    val bottom = visibleReplyItems.maxOf { it.offset + it.size }
                    val visibleTop = layout.viewportStartOffset + with(density) { topClearance.roundToPx() }
                    val visibleBottom = layout.viewportEndOffset - with(density) { measuredBottomClearance.roundToPx() }
                    when {
                        !followingReplies && (bottom <= visibleTop || top >= visibleBottom) -> 0
                        visibleReplyItems.none { it.key == reply.rows.last().key } -> Int.MAX_VALUE
                        bottom - top > visibleBottom - visibleTop -> (bottom - visibleBottom).coerceAtLeast(0)
                        top < visibleTop -> top - visibleTop
                        bottom > visibleBottom -> bottom - visibleBottom
                        else -> 0
                    }
                }.first { it != null } ?: return@LaunchedEffect
                if (replyToReveal != reply) return@LaunchedEffect
                if (scroll == Int.MAX_VALUE) {
                    val lastReplyIndex = chronologicalRows.indexOfFirst { it.item.key == reply.rows.last().key }
                    if (lastReplyIndex >= 0) {
                        submittedPlacement = null
                        historyListState.animateScrollToItem(lastReplyIndex + if (history.hasOlderMessages) 1 else 0)
                    }
                } else if (scroll != 0) {
                    submittedPlacement = null
                    coroutineScope {
                        launch { historyListState.animateScrollBy(scroll.toFloat(), tween(durationMillis = 300)) }.join()
                    }
                }
                if (replyToReveal == reply) replyToReveal = null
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
                                HistoryStatus(history.historyError)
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
                                                if (inReservedTurn) recordReservedRowHeight(item.key, height)
                                                submittedPlacement?.takeIf { it.turnKey == item.key && it.bubbleHeight != height }?.let {
                                                    submittedPlacement = it.copy(bubbleHeight = height)
                                                }
                                            } else null,
                                        )
                                    } else {
                                        val trackInitialOrNewest = useReverseHistoryLayout || item.key == newestRowKey
                                        val trackReveal = item.key in revealRowKeys
                                        val placementListener = if (trackInitialOrNewest || inReservedTurn || trackReveal) {
                                            AssistantContentPlacementListener { measuredContent, height ->
                                                if (trackInitialOrNewest) {
                                                    val next = measuredContent to height
                                                    if (measuredMessages[item.key] != next) measuredMessages[item.key] = next
                                                }
                                                if (inReservedTurn) recordReservedRowHeight(item.key, height)
                                                if (trackReveal && measuredContent == row.text && settledReplyRows[item.key] != row.text) {
                                                    settledReplyRows[item.key] = row.text
                                                }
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
                                                        val height = coordinates.size.height
                                                        if (inReservedTurn) recordReservedRowHeight(item.key, height)
                                                        if (row.role == ChatRole.User) {
                                                            submittedPlacement?.takeIf { it.turnKey == item.key && it.bubbleHeight != height }?.let {
                                                                submittedPlacement = it.copy(bubbleHeight = height)
                                                            }
                                                        }
                                                        if (trackReveal && settledReplyRows[item.key] != row.image.path) {
                                                            settledReplyRows[item.key] = row.image.path
                                                        }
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
                                HistoryStatus(history.historyError)
                            }
                        }
                    }
                }
            }
            val starting = history.isStarting
            val startingWithoutMessages = starting && !history.timeline.hasMessages
            LoadingLayer(startingWithoutMessages,
                Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(top = topClearance))
            ContentReloadProgress((starting || history.loadingHistory) && !startingWithoutMessages,
                Modifier.align(Alignment.TopCenter).padding(top = topClearance))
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
    val displayedMarkdown = if (newestMarkdownState != null) {
        newestMarkdownState
    } else if (cachedMarkdown?.content == content) {
        cachedMarkdown
    } else {
        val parsed = rememberMarkdownState(content, retainState = true, immediate = parseImmediately).state.collectAsState().value
        if (parsed is State.Loading && cachedMarkdown != null) cachedMarkdown else parsed
    }
    val cachedCandidate = (displayedMarkdown as? State.Success)?.takeIf { it.content == content && cachedMarkdown?.content != content }
    val placementModifier = if (onContentPlaced != null || cachedCandidate != null) {
        Modifier.onPlaced { coordinates ->
            if (cachedCandidate != null) {
                parsedMessages[itemKey] = cachedCandidate
            }
            if (onContentPlaced != null && (displayedMarkdown is State.Success || displayedMarkdown is State.Error)) {
                val measuredContent = if (displayedMarkdown is State.Success) displayedMarkdown.content else content
                onContentPlaced.onContentPlaced(measuredContent, coordinates.size.height)
            }
        }
    } else Modifier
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
private fun HistoryStatus(error: String?) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
    }
}
