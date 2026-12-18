package com.zoffl.mybot.ui.chat

import android.net.Uri
import android.view.Surface
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.coerceIn
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.gateway.runtime.ThinkingLevel
import com.zoffl.mybot.stateful.chat.ChatAttachmentStore
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.device.VirtualScreenPreviewState
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.stateful.speech.DictationState
import com.zoffl.mybot.stateful.speech.DictationTranscript
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BotChatDetails(val workingFolder: String, val instructions: String?)

data class ChatDraftState(
    val text: String = "",
    val selectionStart: Int = 0,
    val selectionEnd: Int = 0,
    val attachments: List<ChatImage> = emptyList(),
    val revision: Long = 0L,
    val submittedPrompt: ChatPrompt? = null,
    val editedAfterSubmit: Boolean = false,
    val sending: Boolean = false,
    val steering: Boolean = false,
    val stopping: Boolean = false,
    val clearing: Boolean = false,
    val requestError: String? = null,
    val isImporting: Boolean = false,
    val attachmentError: String? = null,
    val importGeneration: Long = 0L,
    val awaitingSubmittedTurn: Boolean = false,
    val awaitingImagePicker: Boolean = false,
    val pendingCaptureId: String? = null,
)

data class ChatTopBarState(
    val title: String = "Chat",
    val modelName: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val showStop: Boolean = false,
    val stopEnabled: Boolean = false,
    val clearEnabled: Boolean = false,
    val scheduledRuns: Int = 0,
    val previewVisible: Boolean = false,
    val requestError: String? = null,
)

data class ChatHistoryState(
    val cwd: String = OPEN_CHAT_CWD,
    val isGeneralChat: Boolean = true,
    val isStarting: Boolean = true,
    val timeline: ChatTimelineState = ChatTimelineState(),
    val pageRevision: Long = 0,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
    val botDetails: BotChatDetails? = null,
    val awaitingSubmittedTurn: Boolean = false,
)

data class ChatComposerState(
    val activity: PiActivity = PiActivity.Idle,
    val activityMessage: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val inputEnabled: Boolean = false,
    val sendEnabled: Boolean = false,
    val showSteer: Boolean = false,
    val steerEnabled: Boolean = false,
    val attachEnabled: Boolean = false,
    val dictation: DictationState = DictationState.Idle(),
    val dictationEnabled: Boolean = false,
    val chatError: String? = null,
    val draftText: String = "",
    val selectionStart: Int = 0,
    val selectionEnd: Int = 0,
    val attachments: List<ChatImage> = emptyList(),
    val isImporting: Boolean = false,
    val attachmentError: String? = null,
)

sealed interface ChatUiState {
    data class Failed(val cwd: String, val error: String) : ChatUiState
    data class Conversation(
        val opening: Boolean,
        val routeReady: Boolean,
        val topBar: ChatTopBarState,
        val history: ChatHistoryState,
        val composer: ChatComposerState,
        val virtualScreenPreview: VirtualScreenPreviewState = VirtualScreenPreviewState.Hidden,
        val draft: ChatDraftState = ChatDraftState(),
    ) : ChatUiState
}

private sealed interface OpenPhase {
    data object Opening : OpenPhase
    data object Ready : OpenPhase
    data class Failed(val error: String) : OpenPhase
}

private fun decodeImages(encoded: List<String>?): List<ChatImage> =
    encoded.orEmpty().chunked(2).filter { it.size == 2 }.map { ChatImage(it[0], it[1]) }

private fun encodeImages(images: List<ChatImage>): ArrayList<String> =
    ArrayList(images.flatMap { listOf(it.path, it.mimeType) })

private fun readSavedDraft(savedStateHandle: SavedStateHandle): ChatDraftState {
    val text = savedStateHandle.get<String>("draft-text").orEmpty()
    val selection = TextRange(
        savedStateHandle.get<Int>("selection-start") ?: text.length,
        savedStateHandle.get<Int>("selection-end") ?: text.length,
    ).coerceIn(0, text.length)
    val submittedText = savedStateHandle.get<String>("submitted-text")
    val submittedPrompt = submittedText?.let { ChatPrompt(it, decodeImages(savedStateHandle.get<ArrayList<String>>("submitted-attachments"))) }
    return ChatDraftState(
        text = text,
        selectionStart = selection.start,
        selectionEnd = selection.end,
        attachments = decodeImages(savedStateHandle.get<ArrayList<String>>("draft-attachments")),
        submittedPrompt = submittedPrompt,
        editedAfterSubmit = savedStateHandle.get<Boolean>("edited-after-submit") == true,
        awaitingImagePicker = savedStateHandle.get<Boolean>("awaiting-image-picker") == true,
        pendingCaptureId = savedStateHandle.get<String>("pending-capture-id"),
    )
}

private fun buildChatUiState(
    cwd: String,
    phase: OpenPhase,
    projects: ProjectChatsState,
    dictation: DictationState,
    virtualScreenPreview: VirtualScreenPreviewState,
    draft: ChatDraftState,
): ChatUiState {
    if (phase is OpenPhase.Failed) return ChatUiState.Failed(cwd, phase.error)
    val opening = phase is OpenPhase.Opening
    val session = projects.sessions[cwd]
    val project = projects.projects.projects.find { projectCwd(it) == cwd }
    val chat = session?.chat ?: ChatState.Starting()
    val data = chat.data
    val routeReady = !opening && session != null && projects.chat.data.cwd == cwd
    val isResponding = chat is ChatState.Responding
    val isClearing = chat is ChatState.Clearing
    val isStopping = (chat as? ChatState.Responding)?.stopping == true
    val isFailed = chat is ChatState.Failed
    val isStarting = chat is ChatState.Starting
    val isOpen = session?.availability == SessionAvailability.Open
    val pendingControl = isStopping || isClearing
    val canDictate = routeReady && !isFailed && !isClearing
    val visibleDictation = if (dictation is DictationState.Idle && dictation.transcript != null && !canDictate) {
        dictation.copy(transcript = null)
    } else dictation
    val dictationInProgress = visibleDictation !is DictationState.Idle || visibleDictation.transcript != null
    val canSend = routeReady && isOpen && !pendingControl && session.scheduled == 0 && !session.pending &&
        (chat is ChatState.NotStarted || chat is ChatState.Starting || chat is ChatState.Ready) && !dictationInProgress &&
        !draft.sending && !draft.clearing && !draft.isImporting
    val canSteer = routeReady && isOpen && !pendingControl && isResponding && data.agentBusy && !dictationInProgress &&
        !draft.steering && !draft.clearing && !draft.isImporting
    val canStop = routeReady && isOpen && !pendingControl && isResponding && !draft.stopping
    val canClear = routeReady && isOpen && !pendingControl && (chat is ChatState.NotStarted || chat is ChatState.Ready) &&
        !data.agentBusy && !data.loadingHistory && session.scheduled == 0 && !dictationInProgress &&
        !draft.clearing && !draft.sending && !draft.steering && !draft.isImporting
    val canAttach = !opening && session != null && !pendingControl &&
        (chat is ChatState.NotStarted || chat is ChatState.Starting || chat is ChatState.Ready) &&
        !draft.sending && !draft.steering && !draft.clearing && !draft.stopping && !draft.isImporting
    val botDetails = project?.takeIf { session?.hasConfirmedEmptyHistory == true }
        ?.let { BotChatDetails(projectCwd(it), session?.botInstructions) }
    val timeline = if (session != null) chatTimeline(data.messages) else ChatTimelineState()
    return ChatUiState.Conversation(
        opening = opening,
        routeReady = routeReady,
        topBar = ChatTopBarState(
            title = project?.name ?: "Chat",
            modelName = data.modelName,
            thinkingLevel = data.thinkingLevel,
            showStop = isResponding,
            stopEnabled = canStop,
            clearEnabled = canClear,
            scheduledRuns = session?.scheduled ?: 0,
            previewVisible = virtualScreenPreview !is VirtualScreenPreviewState.Hidden,
            requestError = draft.requestError,
        ),
        history = ChatHistoryState(
            cwd = cwd,
            isGeneralChat = cwd == OPEN_CHAT_CWD,
            isStarting = isStarting,
            timeline = timeline,
            pageRevision = data.historyPageRevision,
            hasOlderMessages = data.hasOlderMessages,
            loadingHistory = data.loadingHistory,
            historyError = data.historyError,
            completedAssistantMessage = data.completedAssistantMessage,
            botDetails = botDetails,
            awaitingSubmittedTurn = draft.awaitingSubmittedTurn,
        ),
        composer = ChatComposerState(
            activity = data.activity,
            activityMessage = data.activityMessage,
            thinkingLevel = data.thinkingLevel,
            inputEnabled = !opening && !isFailed,
            sendEnabled = canSend,
            showSteer = isResponding,
            steerEnabled = canSteer,
            attachEnabled = canAttach,
            dictation = visibleDictation,
            dictationEnabled = canDictate && (visibleDictation as? DictationState.Idle)?.transcript == null && !draft.clearing,
            chatError = data.error,
            draftText = draft.text,
            selectionStart = draft.selectionStart,
            selectionEnd = draft.selectionEnd,
            attachments = draft.attachments,
            isImporting = draft.isImporting,
            attachmentError = draft.attachmentError,
        ),
        virtualScreenPreview = virtualScreenPreview,
        draft = draft,
    )
}

class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val dictation: Dictation,
    private val attachments: ChatAttachmentStore,
    private val virtualScreenPreview: VirtualScreenPreview,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    private val cwd: String = projectFolder?.let { "/projects/$it" } ?: OPEN_CHAT_CWD
    private val stateful: Stateful<ChatUiState> = stateful(
        scope = viewModelScope,
        initial = buildChatUiState(
            cwd,
            OpenPhase.Opening,
            projectChats.state.value,
            dictation.state.value,
            virtualScreenPreview.state.value,
            readSavedDraft(savedStateHandle),
        ),
        reduce = { (projects, dict, preview) ->
            val phase = when (this) {
                is ChatUiState.Failed -> OpenPhase.Failed(error)
                is ChatUiState.Conversation -> if (opening) OpenPhase.Opening else OpenPhase.Ready
            }
            val currentDraft = (this as? ChatUiState.Conversation)?.draft ?: readSavedDraft(savedStateHandle)
            buildChatUiState(cwd, phase, projects, dict, preview, currentDraft)
        },
        combined = combine(projectChats.state, dictation.state, virtualScreenPreview.state, ::Triple),
    )
    val state: StateFlow<ChatUiState> = stateful.state

    init {
        viewModelScope.launch { openChat() }
        viewModelScope.launch {
            projectChats.rejectedPrompts
                .filter { it.first == cwd }
                .map { it.second }
                .collect(::restoreRejectedPrompt)
        }
        viewModelScope.launch {
            state
                .map { ((it as? ChatUiState.Conversation)?.composer?.dictation as? DictationState.Idle)?.transcript }
                .distinctUntilChanged()
                .collect { transcript ->
                    if (transcript != null) applyDictationTranscript(transcript)
                }
        }
        viewModelScope.launch {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    val staleId = (state.value as? ChatUiState.Conversation)?.draft?.pendingCaptureId
                    if (staleId != null) {
                        updateDraft { copy(pendingCaptureId = null) }
                        attachments.discardCameraCapture(staleId)
                    }
                }
            }
        }
    }

    private fun persistDraft(draft: ChatDraftState) {
        savedStateHandle["draft-text"] = draft.text
        savedStateHandle["selection-start"] = draft.selectionStart
        savedStateHandle["selection-end"] = draft.selectionEnd
        savedStateHandle["draft-attachments"] = encodeImages(draft.attachments)
        savedStateHandle["submitted-text"] = draft.submittedPrompt?.text
        savedStateHandle["submitted-attachments"] = encodeImages(draft.submittedPrompt?.images.orEmpty())
        savedStateHandle["edited-after-submit"] = draft.editedAfterSubmit
        savedStateHandle["awaiting-image-picker"] = draft.awaitingImagePicker
        savedStateHandle["pending-capture-id"] = draft.pendingCaptureId
    }

    private fun updateDraft(transform: ChatDraftState.() -> ChatDraftState) {
        val projects = projectChats.state.value
        val dict = dictation.state.value
        val preview = virtualScreenPreview.state.value
        stateful.update {
            when (this) {
                is ChatUiState.Failed -> this
                is ChatUiState.Conversation -> {
                    val nextDraft = draft.transform()
                    buildChatUiState(
                        cwd,
                        if (opening) OpenPhase.Opening else OpenPhase.Ready,
                        projects,
                        dict,
                        preview,
                        nextDraft,
                    )
                }
            }
        }
        (state.value as? ChatUiState.Conversation)?.draft?.let(::persistDraft)
    }

    private fun applyDictationTranscript(transcript: DictationTranscript) {
        val current = (state.value as? ChatUiState.Conversation)?.draft ?: return
        val selection = TextRange(current.selectionStart, current.selectionEnd).coerceIn(0, current.text.length)
        val inserted = ChatDraftPrompt(current.text, selection).insertDictation(transcript.text)
        if (dictation.consumeTranscript(transcript.id)) {
            updateDraft {
                copy(
                    text = inserted.text,
                    selectionStart = inserted.selection.start,
                    selectionEnd = inserted.selection.end,
                    revision = revision + 1L,
                    editedAfterSubmit = true,
                )
            }
        }
    }

    private fun restoreRejectedPrompt(rejected: ChatPrompt) {
        updateDraft {
            val accepts = submittedPrompt == null || (!editedAfterSubmit && submittedPrompt == rejected)
            if (accepts && text.isEmpty() && attachments.isEmpty()) {
                copy(
                    text = rejected.text,
                    attachments = rejected.images,
                    selectionStart = rejected.text.length,
                    selectionEnd = rejected.text.length,
                    revision = revision + 1L,
                    editedAfterSubmit = true,
                    awaitingSubmittedTurn = false,
                )
            } else {
                copy(awaitingSubmittedTurn = false)
            }
        }
    }

    private suspend fun openChat() {
        try {
            projectChats.select(projectFolder).getOrElse { error ->
                currentCoroutineContext().ensureActive()
                stateful.update { ChatUiState.Failed(cwd, error) }
                return
            }
            currentCoroutineContext().ensureActive()
            stateful.update {
                val currentDraft = (this as? ChatUiState.Conversation)?.draft ?: readSavedDraft(savedStateHandle)
                buildChatUiState(cwd, OpenPhase.Ready, projectChats.state.value, dictation.state.value, virtualScreenPreview.state.value, currentDraft)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            stateful.update { ChatUiState.Failed(cwd, error.message ?: "Could not open the project.") }
        }
    }

    fun updateDraftEditor(text: String, selectionStart: Int, selectionEnd: Int) {
        val clamped = TextRange(selectionStart, selectionEnd).coerceIn(0, text.length)
        updateDraft {
            if (this.text != text) {
                copy(
                    text = text,
                    selectionStart = clamped.start,
                    selectionEnd = clamped.end,
                    revision = revision + 1L,
                    editedAfterSubmit = true,
                )
            } else if (this.selectionStart != clamped.start || this.selectionEnd != clamped.end) {
                copy(selectionStart = clamped.start, selectionEnd = clamped.end)
            } else {
                this
            }
        }
    }

    fun removeDraftAttachment(image: ChatImage) {
        updateDraft {
            copy(
                attachments = attachments.filterNot { it.path == image.path },
                revision = revision + 1L,
                editedAfterSubmit = true,
            )
        }
    }

    fun onSubmittedTurnShown() {
        updateDraft { if (awaitingSubmittedTurn) copy(awaitingSubmittedTurn = false) else this }
    }

    fun submitDraft(isSteer: Boolean) {
        val conversation = state.value as? ChatUiState.Conversation ?: return
        val draft = conversation.draft
        val hasDraftContent = draft.text.isNotBlank() || draft.attachments.isNotEmpty()
        val allowed = if (isSteer) conversation.composer.steerEnabled && hasDraftContent else conversation.composer.sendEnabled && hasDraftContent
        if (!allowed) return
        val prompt = ChatPrompt(draft.text, draft.attachments)
        val revision = draft.revision
        updateDraft {
            copy(
                sending = if (isSteer) sending else true,
                steering = if (isSteer) true else steering,
                requestError = null,
                submittedPrompt = prompt,
                editedAfterSubmit = false,
            )
        }
        viewModelScope.launch {
            try {
                when (val result = if (isSteer) steer(prompt) else send(prompt)) {
                    is Result.Success -> updateDraft {
                        if (this.revision == revision) {
                            copy(
                                text = "",
                                attachments = emptyList(),
                                selectionStart = 0,
                                selectionEnd = 0,
                                revision = this.revision + 1L,
                                awaitingSubmittedTurn = true,
                            )
                        } else {
                            copy(awaitingSubmittedTurn = true)
                        }
                    }
                    is Result.Failure -> updateDraft { copy(requestError = result.error) }
                }
            } finally {
                updateDraft { copy(sending = if (isSteer) sending else false, steering = if (isSteer) false else steering) }
            }
        }
    }

    fun stopResponding() {
        val conversation = state.value as? ChatUiState.Conversation ?: return
        if (!conversation.topBar.stopEnabled) return
        updateDraft { copy(stopping = true, requestError = null) }
        viewModelScope.launch {
            try {
                val result = stop()
                if (result is Result.Failure) updateDraft { copy(requestError = result.error) }
            } finally {
                updateDraft { copy(stopping = false) }
            }
        }
    }

    fun requestClearChat() {
        val conversation = state.value as? ChatUiState.Conversation ?: return
        if (!conversation.topBar.clearEnabled) return
        val revision = conversation.draft.revision
        updateDraft { copy(clearing = true, requestError = null) }
        viewModelScope.launch {
            try {
                when (val result = clearChat()) {
                    is Result.Success -> {
                        val staleCaptureId = (state.value as? ChatUiState.Conversation)?.draft?.pendingCaptureId
                        updateDraft {
                            val clearedDraft = if (this.revision == revision) {
                                copy(
                                    text = "",
                                    attachments = emptyList(),
                                    selectionStart = 0,
                                    selectionEnd = 0,
                                    revision = this.revision + 1L,
                                )
                            } else this
                            clearedDraft.copy(
                                editedAfterSubmit = true,
                                importGeneration = importGeneration + 1L,
                                attachmentError = null,
                                awaitingImagePicker = false,
                                pendingCaptureId = null,
                            )
                        }
                        if (staleCaptureId != null) attachments.discardCameraCapture(staleCaptureId)
                    }
                    is Result.Failure -> updateDraft { copy(requestError = result.error) }
                }
            } finally {
                updateDraft { copy(clearing = false) }
            }
        }
    }

    fun startImagePicker(): Boolean {
        val draft = (state.value as? ChatUiState.Conversation)?.draft ?: return false
        if (draft.awaitingImagePicker) return false
        updateDraft { copy(awaitingImagePicker = true, attachmentError = null) }
        return true
    }

    fun failImagePicker(message: String) {
        updateDraft { copy(awaitingImagePicker = false, attachmentError = message) }
    }

    fun handleImagePickerResult(uri: Uri?) {
        val wasAwaiting = (state.value as? ChatUiState.Conversation)?.draft?.awaitingImagePicker == true
        updateDraft { copy(awaitingImagePicker = false) }
        if (wasAwaiting && uri != null) {
            startAttachmentImport { importAttachment(uri) }
        }
    }

    suspend fun beginCameraCapture(): PreparedCameraCapture? {
        val draft = (state.value as? ChatUiState.Conversation)?.draft ?: return null
        if (draft.pendingCaptureId != null) return null
        val clearStamp = draft.importGeneration
        val created = when (val result = createCameraCapture()) {
            is Result.Success -> result.value
            is Result.Failure -> {
                updateDraft { copy(attachmentError = result.error) }
                return null
            }
        }
        val current = (state.value as? ChatUiState.Conversation)?.draft
        if (current == null || current.importGeneration != clearStamp || current.pendingCaptureId != null) {
            attachments.discardCameraCapture(created.id)
            return null
        }
        updateDraft { copy(pendingCaptureId = created.id, attachmentError = null) }
        return created
    }

    fun failCameraLaunch(captureId: String, message: String) {
        updateDraft {
            copy(
                pendingCaptureId = if (pendingCaptureId == captureId) null else pendingCaptureId,
                attachmentError = message,
            )
        }
        viewModelScope.launch { attachments.discardCameraCapture(captureId) }
    }

    fun handleCameraCaptureResult(photoTaken: Boolean) {
        val captureId = (state.value as? ChatUiState.Conversation)?.draft?.pendingCaptureId ?: return
        updateDraft { copy(pendingCaptureId = null) }
        if (photoTaken) {
            startAttachmentImport { importCameraCapture(captureId) }
        } else {
            viewModelScope.launch { attachments.discardCameraCapture(captureId) }
        }
    }

    private fun startAttachmentImport(import: suspend () -> Result<ChatImage, String>) {
        val generation = ((state.value as? ChatUiState.Conversation)?.draft?.importGeneration ?: 0L) + 1L
        updateDraft { copy(importGeneration = generation, isImporting = true, attachmentError = null) }
        viewModelScope.launch {
            try {
                when (val result = captureResult({ it.message ?: "Could not attach the image." }) { import() }.flatMap { it }) {
                    is Result.Success -> updateDraft {
                        if (importGeneration == generation) {
                            copy(
                                attachments = attachments + result.value,
                                revision = revision + 1L,
                                editedAfterSubmit = true,
                            )
                        } else this
                    }
                    is Result.Failure -> updateDraft {
                        if (importGeneration == generation) copy(attachmentError = result.error) else this
                    }
                }
            } finally {
                updateDraft { if (importGeneration == generation) copy(isImporting = false) else this }
            }
        }
    }

    suspend fun loadOlder(): Result<Unit, String> = projectChats.loadOlder(cwd)

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure("Enter a message or attach an image.")
        return projectChats.send(cwd, prompt)
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure("Enter a message or attach an image.")
        return projectChats.steer(cwd, prompt)
    }

    suspend fun stop(): Result<Unit, String> = projectChats.stop(cwd)

    suspend fun clearChat(): Result<Unit, String> {
        val result = projectChats.clear(cwd)
        if (result is Result.Success) dictation.cancel()
        return result
    }

    suspend fun createCameraCapture(): Result<PreparedCameraCapture, String> = attachments.createCameraCapture()

    suspend fun discardCameraCapture(id: String) = attachments.discardCameraCapture(id)

    suspend fun importAttachment(uri: Uri): Result<ChatImage, String> = attachments.importAttachment(cwd, uri)

    suspend fun importCameraCapture(id: String): Result<ChatImage, String> = attachments.importCameraCapture(cwd, id)

    fun toggleDictation() {
        viewModelScope.launch { dictation.toggle() }
    }

    fun cancelDictation() {
        dictation.cancel()
    }

    fun toggleVirtualScreenPreview() {
        virtualScreenPreview.toggle()
    }

    fun hideVirtualScreenPreview() {
        virtualScreenPreview.hide()
    }

    fun attachVirtualScreenSurface(surface: Surface) {
        virtualScreenPreview.attachSurface(surface)
    }

    fun detachVirtualScreenSurface(surface: Surface) {
        virtualScreenPreview.detachSurface(surface)
    }

    override fun onCleared() {
        dictation.cancel()
        virtualScreenPreview.hide()
    }
}
