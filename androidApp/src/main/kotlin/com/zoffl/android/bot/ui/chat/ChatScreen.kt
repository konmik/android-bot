package com.zoffl.android.bot.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.coerceIn
import androidx.compose.ui.text.input.TextFieldValue
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.ui.Destination
import com.zoffl.android.bot.ui.components.AppOutlinedButton
import com.zoffl.android.bot.ui.components.asString
import com.zoffl.android.bot.ui.viewModelArguments
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun ChatScreen(
    onBack: () -> Unit = {},
    destination: Destination.Chat = Destination.Chat(),
    model: ChatViewModel = koinViewModel(key = "chat-${destination.projectFolder}", extras = viewModelArguments { putString("project-folder", destination.projectFolder) }),
) {
    val state by model.state.collectAsState()
    Box(Modifier.fillMaxSize()) {
        when (val current = state) {
            is ChatUiState.Failed -> Column { Text(current.error.asString()); AppOutlinedButton(onClick = onBack) { Text(stringResource(R.string.common_back)) } }
            is ChatUiState.Conversation -> ChatContent(state = current, onBack = onBack, chatModel = model)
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
    val preparingCamera: Boolean,
)

private fun decodeImages(encoded: List<String>): List<ChatImage> =
    encoded.chunked(2).filter { it.size == 2 }.map { ChatImage(it[0], it[1]) }

private fun encodeImages(images: List<ChatImage>): List<String> =
    images.flatMap { listOf(it.path, it.mimeType) }

private fun hasDraftContent(draftText: String, attachments: List<ChatImage>): Boolean =
    draftText.isNotBlank() || attachments.isNotEmpty()

private fun isIdleForDraftActions(busy: ChatBusyState): Boolean =
    !busy.clearing && !busy.isImporting && !busy.preparingCamera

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

private fun hasChatError(chatError: UiText?, requestError: UiText?): Boolean =
    chatError != null || requestError != null

private fun isDraftEmpty(draftText: String, savedAttachments: List<String>): Boolean =
    draftText.isEmpty() && savedAttachments.isEmpty()

private fun matchesSubmittedPrompt(
    rejected: ChatPrompt,
    submittedText: String?,
    submittedAttachments: List<String>,
    editedAfterSubmit: Boolean,
): Boolean = submittedText == null || (!editedAfterSubmit && ChatPrompt(submittedText, decodeImages(submittedAttachments)) == rejected)

private fun shouldRestoreRejectedPrompt(
    rejected: ChatPrompt,
    submittedText: String?,
    submittedAttachments: List<String>,
    editedAfterSubmit: Boolean,
    draftText: String,
    savedAttachments: List<String>,
): Boolean = isDraftEmpty(draftText, savedAttachments) &&
    matchesSubmittedPrompt(rejected, submittedText, submittedAttachments, editedAfterSubmit)

private suspend fun runAttachmentImport(
    fallbackError: String,
    import: suspend () -> Result<ChatImage, String>,
): Result<ChatImage, String> = coroutineScope {
    try {
        import()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.Failure(chatFailureMessage(failure, fallbackError))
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
    val cwd = state.cwd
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
    var requestError by remember(cwd) { mutableStateOf<UiText?>(null) }
    var requestErrorGeneration by remember(cwd) { mutableStateOf(0L) }
    var linkOpenJob by remember(cwd) { mutableStateOf<Job?>(null) }
    var isImporting by remember(cwd) { mutableStateOf(false) }
    var preparingCamera by remember(cwd) { mutableStateOf(false) }
    var importJob by remember(cwd) { mutableStateOf<Job?>(null) }
    var attachmentError by remember(cwd) { mutableStateOf<String?>(null) }
    var importGeneration by remember(cwd) { mutableStateOf(0L) }
    var clearGeneration by rememberSaveable(cwd) { mutableStateOf(0) }
    var awaitingSubmittedTurn by remember(cwd) { mutableStateOf(false) }
    val actionScope = key(cwd) { rememberCoroutineScope() }
    val attachFallback = stringResource(R.string.chat_error_attach_image)

    val rejectedPrompt = state.rejectedPrompt
    LaunchedEffect(rejectedPrompt?.id) {
        if (rejectedPrompt != null && chatModel.consumeRejectedPrompt(rejectedPrompt.id)) {
            val rejected = rejectedPrompt.prompt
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

    val busy = ChatBusyState(sending, steering, stopping, clearing, isImporting, preparingCamera)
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

    fun resetRequestError(): Long {
        val generation = ++requestErrorGeneration
        requestError = null
        return generation
    }

    fun setRequestErrorIfCurrent(generation: Long, error: UiText) {
        if (requestErrorGeneration == generation) requestError = error
    }

    fun openLink(uri: String) {
        linkOpenJob?.cancel()
        val generation = resetRequestError()
        linkOpenJob = actionScope.launch {
            chatModel.openLink(uri).handleFailure { setRequestErrorIfCurrent(generation, it) }
        }
    }

    fun finishSubmit(revision: Long, errorGeneration: Long, result: Result<Unit, UiText>) {
        when (result) {
            is Result.Success -> {
                if (draftRevision == revision) clearDraft()
                awaitingSubmittedTurn = true
            }
            is Result.Failure -> setRequestErrorIfCurrent(errorGeneration, result.error)
        }
    }

    suspend fun dispatchPrompt(isSteer: Boolean, prompt: ChatPrompt): Result<Unit, UiText> =
        if (isSteer) chatModel.steer(prompt) else chatModel.send(prompt)

    fun submitDraft(isSteer: Boolean) {
        val allowed = if (isSteer) flags.steerEnabled else flags.sendEnabled
        if (!allowed) return
        val prompt = ChatPrompt(draftText, attachments)
        val revision = draftRevision
        val errorGeneration = resetRequestError()
        setSubmitting(isSteer, true)
        submittedText = prompt.text
        submittedAttachments = encodeImages(prompt.images)
        editedAfterSubmit = false
        actionScope.launch {
            try {
                finishSubmit(revision, errorGeneration, dispatchPrompt(isSteer, prompt))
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
        if (importGeneration == generation) {
            isImporting = false
            importJob = null
        }
    }

    fun startImport(import: suspend () -> Result<ChatImage, String>) {
        importJob?.cancel()
        val generation = ++importGeneration
        isImporting = true
        attachmentError = null
        importJob = actionScope.launch {
            try {
                finishImport(generation, runAttachmentImport(attachFallback, import))
            } finally {
                clearImporting(generation)
            }
        }
    }

    fun cancelPendingJobs() {
        importJob?.cancel()
        importJob = null
        linkOpenJob?.cancel()
        linkOpenJob = null
    }

    fun finishClear(revision: Long, errorGeneration: Long, result: Result<Unit, String>) {
        when (result) {
            is Result.Success -> {
                if (draftRevision == revision) clearDraft()
                cancelPendingJobs()
                isImporting = false
                awaitingSubmittedTurn = false
                submittedText = null
                submittedAttachments = emptyList()
                editedAfterSubmit = true
                clearGeneration++
                importGeneration++
                attachmentError = null
            }
            is Result.Failure -> setRequestErrorIfCurrent(errorGeneration, UiText.Literal(result.error))
        }
    }

    var showClearDialog by rememberSaveable(cwd) { mutableStateOf(false) }
    var showReportDialog by rememberSaveable(cwd) { mutableStateOf(false) }
    var showReportSubmittedDialog by rememberSaveable(cwd) { mutableStateOf(false) }
    val hasContentToClear = hasContentToClear(topBar, draftText, attachments)

    fun performClear() {
        if (!flags.clearEnabled) return
        clearing = true
        val errorGeneration = resetRequestError()
        val revision = draftRevision
        actionScope.launch {
            try {
                finishClear(revision, errorGeneration, chatModel.clearChat())
            } finally {
                clearing = false
            }
        }
    }

    val uriHandler = remember(cwd, chatModel, actionScope) {
        object : UriHandler {
            override fun openUri(uri: String) = openLink(uri)
        }
    }

    CompositionLocalProvider(LocalUriHandler provides uriHandler) {
        ChatConversationLayout(
            history = history,
            cwd = cwd,
            awaitingSubmittedTurn = awaitingSubmittedTurn,
            hasError = hasChatError(composer.chatError, requestError),
            onSubmittedTurnShown = { awaitingSubmittedTurn = false },
            onRequestOlderMessages = chatModel::loadOlder,
            topBar = {
                ChatTopBar(
                    state = topBar,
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
                        val errorGeneration = resetRequestError()
                        actionScope.launch {
                            try {
                                chatModel.stop().handleFailure { setRequestErrorIfCurrent(errorGeneration, UiText.Literal(it)) }
                            } finally {
                                stopping = false
                            }
                        }
                    },
                    onClear = {
                        if (!flags.clearEnabled) return@ChatTopBar
                        if (hasContentToClear) showClearDialog = true else performClear()
                    },
                    onReport = { showReportDialog = true },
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
                    onToggleDictation = {
                        if (flags.dictationEnabled) {
                            actionScope.launch { chatModel.toggleDictation() }
                        }
                    },
                    onCancelDictation = chatModel::cancelDictation,
                ) {
                    ImageAttachmentMenu(
                        cwd = cwd,
                        clearGeneration = clearGeneration,
                        enabled = flags.attachEnabled,
                        error = attachmentError,
                        preparingCamera = preparingCamera,
                        onPreparingCameraChange = { preparingCamera = it },
                        onCreateCameraCapture = chatModel::createCameraCapture,
                        onImportPickedImage = { uri -> startImport { chatModel.importAttachment(uri) } },
                        onImportCameraCapture = { id -> startImport { chatModel.importCameraCapture(id) } },
                        onError = { attachmentError = it },
                    )
                }
            },
        )
    }

    ChatDialogs(
        showClearDialog = canShowClearDialog(showClearDialog, flags),
        showReportDialog = showReportDialog,
        showReportSubmittedDialog = showReportSubmittedDialog,
        onDismissClear = { showClearDialog = false },
        onConfirmClear = {
            showClearDialog = false
            performClear()
        },
        onDismissReport = { showReportDialog = false },
        onSubmittedReport = {
            showReportDialog = false
            showReportSubmittedDialog = true
        },
        onDismissReportSubmitted = { showReportSubmittedDialog = false },
        chatModel = chatModel,
    )
}

private fun hasContentToClear(topBar: ChatTopBarState, draftText: String, attachments: List<ChatImage>): Boolean =
    topBar.hasHistoryToClear || hasDraftContent(draftText, attachments)

private fun canShowClearDialog(showClearDialog: Boolean, flags: ChatActionFlags): Boolean =
    showClearDialog && flags.clearEnabled
