package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.annotation.MainThread
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.CompletedAssistantMessage
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

data class ChatDraftState(val text: String = "", val attachments: List<ChatImage> = emptyList())

data class CameraCaptureTarget(val path: String, val uri: Uri, val clearId: String?)

data class ChatUiState(
    val topBar: ChatTopBarState = ChatTopBarState(),
    val history: ChatHistoryState = ChatHistoryState(),
    val composer: ChatComposerState = ChatComposerState(),
    val context: ChatContextState = ChatContextState(),
    val requests: ChatRequestsState = ChatRequestsState(),
)

private data class ChatViewModelState(
    val ui: ChatUiState = ChatUiState(),
    val attachmentWork: AttachmentWork = AttachmentWork(),
    val draftRecovery: DraftRecovery = DraftRecovery.Available,
    val draftRevision: Long = 0,
    val emptyBotHistory: EmptyBotHistory? = null,
    val emptyHistoryGeneration: Long = 0,
)

private data class EmptyBotHistory(
    val project: Project,
    val revision: Long,
    val generation: Long,
)

private sealed interface DraftRecovery {
    data object Available : DraftRecovery
    data class Submitted(val prompt: ChatPrompt, val edited: Boolean = false) : DraftRecovery
}

private fun DraftRecovery.accepts(prompt: ChatPrompt): Boolean = when (this) {
    DraftRecovery.Available -> true
    is DraftRecovery.Submitted -> !edited && this.prompt == prompt
}

private fun DraftRecovery.afterEdit(): DraftRecovery = when (this) {
    DraftRecovery.Available -> this
    is DraftRecovery.Submitted -> copy(edited = true)
}

data class ChatTopBarState(
    val title: String = "Chat",
    val activity: PiActivity = PiActivity.Idle,
    val activityMessage: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val modelName: String? = null,
)

data class ChatHistoryState(
    val cwd: String? = null,
    val phase: ChatPhase = ChatPhase.Starting,
    val timeline: ChatTimelineState = ChatTimelineState(),
    val pageRevision: Long = 0,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
    val botDetails: BotChatDetails? = null,
)

data class ChatComposerState(
    val draft: ChatDraftState = ChatDraftState(),
    val attachmentMenu: ChatAttachmentMenuState = ChatAttachmentMenuState(),
    val error: String? = null,
    val promptRejected: Boolean = false,
    val dictation: ChatDictationUiState = ChatDictationUiState(),
    val draftRestorationId: String? = null,
)

data class ChatDictationUiState(
    val recognition: DictationState = DictationState(),
    val transcript: DictationTranscript? = null,
)

data class ChatAttachmentMenuState(
    val isImporting: Boolean = false,
    val error: String? = null,
    val clearId: String? = null,
)

data class BotChatDetails(
    val workingFolder: String,
    val instructions: String?,
)

data class ChatContextState(
    val routeAccess: ChatRouteAccess = ChatRouteAccess.Unavailable,
    val isOpeningProject: Boolean = false,
    val error: String? = null,
    val availability: SessionAvailability? = null,
    val pendingPrompt: Boolean = false,
    val scheduledRuns: Int = 0,
    val agentBusy: Boolean = false,
    val pendingControl: ChatControl? = null,
)

enum class ChatRouteAccess { Unavailable, Opening, Ready }

data class ChatRequestsState(
    val sendsInFlight: Int = 0,
    val steersInFlight: Int = 0,
    val clearsInFlight: Int = 0,
    val stopRequestsInFlight: Int = 0,
    val error: String? = null,
)

private fun ChatUiState.canUseReadyRoute(): Boolean = context.routeAccess == ChatRouteAccess.Ready

private fun ChatUiState.canEnqueueDraftPrompt(): Boolean = canUseReadyRoute() && context.availability == SessionAvailability.Open &&
    context.pendingControl == null && !composer.attachmentMenu.isImporting &&
    (composer.draft.text.isNotBlank() || composer.draft.attachments.isNotEmpty())

private fun ChatUiState.canSubmitPrompt(): Boolean = canEnqueueDraftPrompt() &&
    context.scheduledRuns == 0 && !context.pendingPrompt &&
    history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready)

private fun ChatUiState.canSteerPrompt(): Boolean = canEnqueueDraftPrompt() &&
    history.phase == ChatPhase.Responding && context.agentBusy

private fun ChatUiState.canDictateChatPrompt(): Boolean =
    canUseReadyRoute() && requests.clearsInFlight == 0 &&
        history.phase != ChatPhase.Failed && context.pendingControl != ChatControl.Clear

private fun ChatUiState.canControl(): Boolean =
    context.routeAccess == ChatRouteAccess.Ready &&
        context.availability == SessionAvailability.Open && context.pendingControl == null

private fun ChatUiState.canStopConversation(): Boolean = canControl() && history.phase == ChatPhase.Responding

private fun ChatUiState.canClearConversation(): Boolean = canControl() &&
    history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) &&
    !context.agentBusy && !history.loadingHistory && context.scheduledRuns == 0 && !composer.attachmentMenu.isImporting

private fun ChatUiState.dictationInProgress(): Boolean =
    composer.dictation.recognition.phase != DictationPhase.Idle || composer.dictation.transcript != null

fun ChatUiState.canSendDraft(): Boolean =
    requests.sendsInFlight == 0 && !dictationInProgress() && canSubmitPrompt()

fun ChatUiState.canSteerDraft(): Boolean =
    requests.steersInFlight == 0 && !dictationInProgress() && canSteerPrompt()

fun ChatUiState.canStopChat(): Boolean = requests.stopRequestsInFlight == 0 && canStopConversation()

fun ChatUiState.canClearChat(): Boolean =
    requests.clearsInFlight == 0 && !dictationInProgress() && canClearConversation()

fun ChatUiState.canToggleDictation(): Boolean =
    canDictateChatPrompt() && composer.dictation.transcript == null

fun ChatUiState.canAttachImage(): Boolean =
    context.error == null && context.routeAccess != ChatRouteAccess.Opening && history.cwd != null &&
        history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) &&
        requests.sendsInFlight == 0 && requests.steersInFlight == 0 && requests.clearsInFlight == 0 &&
    requests.stopRequestsInFlight == 0 && context.pendingControl == null && !composer.attachmentMenu.isImporting

private data class ChatObservation(
    val session: ProjectSessionState,
    val projects: ProjectChatsState,
    val timeline: ChatTimelineState? = null,
)

private fun ChatViewModelState.withObservation(observation: ChatObservation): ChatViewModelState {
    val (session, projects, timeline) = observation
    val cwd = ui.history.cwd
    val project = projects.projects.projects.find { it.cwd == cwd }
    val conversation = session.chat
    val confirmedEmptyBot = project?.takeIf { session.hasConfirmedEmptyHistory && it.sessionId == session.id }
    val nextEmptyHistory = confirmedEmptyBot?.let { bot ->
        emptyBotHistory?.takeIf { it.project == bot && it.revision == conversation.historyPageRevision }
            ?: EmptyBotHistory(bot, conversation.historyPageRevision, emptyHistoryGeneration + 1)
    }
    val routeAccess = when {
        ui.context.isOpeningProject -> ChatRouteAccess.Opening
        projects.chat.cwd != cwd -> ChatRouteAccess.Unavailable
        else -> ChatRouteAccess.Ready
    }
    return copy(
        ui = ui.copy(
            topBar = ui.topBar.copy(
                title = project?.name ?: "Chat",
                activity = conversation.activity,
                activityMessage = conversation.activityMessage,
                thinkingLevel = conversation.thinkingLevel,
                modelName = conversation.modelName,
            ),
            history = ChatHistoryState(
                cwd = cwd,
                phase = conversation.phase,
                timeline = timeline ?: ui.history.timeline,
                pageRevision = conversation.historyPageRevision,
                hasOlderMessages = conversation.hasOlderMessages,
                loadingHistory = conversation.loadingHistory,
                historyError = conversation.historyError,
                completedAssistantMessage = conversation.completedAssistantMessage,
                botDetails = nextEmptyHistory?.let { emptyHistory ->
                    ui.history.botDetails?.takeIf { emptyHistory == emptyBotHistory }
                        ?: BotChatDetails(emptyHistory.project.cwd, null)
                },
            ),
            composer = ui.composer.copy(
                error = conversation.error,
                promptRejected = conversation.rejectedPrompt != null,
            ),
            context = ui.context.copy(
                routeAccess = routeAccess,
                error = null,
                availability = session.availability,
                pendingPrompt = session.pending,
                scheduledRuns = session.scheduled,
                agentBusy = conversation.agentBusy,
                pendingControl = conversation.pendingControl,
            ),
        ),
        emptyBotHistory = nextEmptyHistory,
        emptyHistoryGeneration = nextEmptyHistory?.generation ?: emptyHistoryGeneration,
    )
}

private fun ChatViewModelState.withContextError(error: String): ChatViewModelState = copy(
    ui = ui.copy(
        topBar = ChatTopBarState(),
        history = ChatHistoryState(cwd = ui.history.cwd),
        composer = ui.composer.copy(
            error = null,
            promptRejected = false,
            dictation = ChatDictationUiState(),
        ),
        context = ChatContextState(error = error),
    ),
    emptyBotHistory = null,
)

private fun ChatViewModelState.withAttachmentMenu(
    menu: ChatAttachmentMenuState,
    work: AttachmentWork = attachmentWork,
): ChatViewModelState = copy(ui = ui.copy(composer = ui.composer.copy(attachmentMenu = menu)), attachmentWork = work)

private fun ChatViewModelState.isImporting(revision: Long): Boolean =
    attachmentWork.importRevision == revision && ui.composer.attachmentMenu.isImporting

private data class AttachmentWork(
    val active: Boolean = false,
    val pendingCameraPath: String? = null,
    val importRevision: Long = 0,
)

class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    dictationSessions: DictationSessions,
    private val androidMicrophonePermission: AndroidMicrophonePermission,
    private val cameraCaptures: CameraCaptures,
    private val projectStore: ProjectStore,
    private val images: StoredChatImages,
    private val projectLock: ProjectLock,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    private val cwd: String = projectFolder?.let { "/projects/$it" } ?: OPEN_CHAT_CWD
    private val internal = MutableStateFlow(initialState())
    private val mutableState = MutableStateFlow(internal.value.ui)
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()
    private val dictationSession = dictationSessions.create()
    private val draftCommands = Mutex()

    init {
        viewModelScope.launch { openChat() }
        viewModelScope.launch {
            internal.map { it.emptyBotHistory }.distinctUntilChanged().collectLatest { emptyHistory ->
                if (emptyHistory != null) loadBotInstructions(emptyHistory)
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictationSession.transcripts.collect { transcript ->
                if (canDictateNow()) {
                    updateState { current ->
                        val composer = current.ui.composer
                        current.copy(ui = current.ui.copy(composer = composer.copy(dictation = composer.dictation.copy(transcript = transcript))))
                    }
                }
            }
        }
        viewModelScope.launch {
            dictationSession.state.collect { recognition ->
                updateState { current ->
                    val composer = current.ui.composer
                    current.copy(ui = current.ui.copy(composer = composer.copy(dictation = composer.dictation.copy(recognition = recognition))))
                }
            }
        }
        viewModelScope.launch {
            state.map(ChatUiState::canDictateChatPrompt).distinctUntilChanged().collect(dictationSession::setEnabled)
        }
    }

    private fun updateState(transform: (ChatViewModelState) -> ChatViewModelState): ChatViewModelState =
        internal.updateAndGet(transform).also { mutableState.value = it.ui }

    private fun getAndUpdateState(transform: (ChatViewModelState) -> ChatViewModelState): ChatViewModelState {
        val previous = internal.getAndUpdate(transform)
        mutableState.value = internal.value.ui
        return previous
    }

    private fun initialState(): ChatViewModelState {
        val draft = ChatDraftState(
            text = savedStateHandle["prompt"] ?: "",
            attachments = savedStateHandle.get<ArrayList<String>>("attachments").orEmpty()
                .chunked(2).map { ChatImage(it[0], it[1]) },
        )
        val initial = ChatViewModelState(
            ui = ChatUiState(
                history = ChatHistoryState(cwd = cwd),
                composer = ChatComposerState(draft = draft),
                context = ChatContextState(routeAccess = ChatRouteAccess.Opening, isOpeningProject = true),
            ),
        )
        return projectSession().map { session ->
            val sessionState = session.state.value
            initial.withObservation(ChatObservation(sessionState, projectChats.state.value,
                chatTimeline(sessionState.chat.messages)))
        }.getOrElse { initial }
    }

    fun restoreSavedDraft(text: String, attachments: List<ChatImage>) {
        if (text.isEmpty() && attachments.isEmpty()) return
        val restored = ChatDraftState(text, attachments)
        var applied = false
        updateState { current ->
            val draft = current.ui.composer.draft
            if (current.draftRevision != 0L || draft.text.isNotEmpty() || draft.attachments.isNotEmpty()) current
            else {
                applied = true
                current.copy(
                    ui = current.ui.copy(composer = current.ui.composer.copy(draft = restored)),
                    draftRevision = 1,
                )
            }
        }
        if (applied) saveDraftSnapshot(restored)
    }

    private suspend fun openChat() {
        try {
            projectChats.select(projectFolder).getOrElse { error ->
                currentCoroutineContext().ensureActive()
                updateState { it.withContextError(error) }
                return
            }
            currentCoroutineContext().ensureActive()
            val session = projectSession().getOrElse { error ->
                updateState { it.withContextError(error) }
                return
            }
            updateState { current ->
                current.copy(ui = current.ui.copy(context = current.ui.context.copy(isOpeningProject = false))).withObservation(
                    ChatObservation(session.state.value, projectChats.state.value,
                        chatTimeline(session.state.value.chat.messages)),
                )
            }
            viewModelScope.launch { observeSession(session) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            updateState { it.withContextError(error.message ?: "Could not open the project.") }
        }
    }

    private suspend fun observeSession(session: ProjectSession) = coroutineScope {
        launch {
            var previousRejection: ChatPrompt? = null
            session.state.map { it.chat.rejectedPrompt }.distinctUntilChanged().collect { rejected ->
                if (rejected == previousRejection) return@collect
                previousRejection = rejected
                val current = internal.value
                val draft = current.ui.composer.draft
                if (rejected != null && current.draftRecovery.accepts(rejected) && draft.text.isEmpty() && draft.attachments.isEmpty()) {
                    saveDraft(ChatDraftState(rejected.text, rejected.images.toList()), UUID.randomUUID().toString())
                }
            }
        }
        val conversation = session.state.map { it to chatTimeline(it.chat.messages) }
        combine(conversation, projectChats.state) { (sessionState, timeline), projectsState ->
            ChatObservation(sessionState, projectsState, timeline)
        }.collect { observation ->
            updateState { it.withObservation(observation) }
        }
    }

    private fun projectSession(): Result<ProjectSession, String> = projectChats.context(cwd)

    private fun commandContext(): Result<Pair<ProjectSession, ChatUiState>, String> {
        val current = internal.value
        current.ui.context.error?.let { return Result.Failure(it) }
        return projectSession().map { session ->
            val observation = ChatObservation(session.state.value, projectChats.state.value)
            session to current.withObservation(observation).ui
        }
    }

    private suspend fun loadBotInstructions(emptyHistory: EmptyBotHistory) {
        if (internal.value.emptyBotHistory != emptyHistory) return
        val instructions = projectStore.readInstructions(emptyHistory.project)
            .getOrElse { null }?.takeUnless { it.isBlank() }
        currentCoroutineContext().ensureActive()
        updateState { current ->
            if (current.emptyBotHistory != emptyHistory) current
            else current.copy(ui = current.ui.copy(history = current.ui.history.copy(botDetails = BotChatDetails(emptyHistory.project.cwd, instructions))))
        }
    }

    suspend fun loadOlder() {
        val (target, current) = commandContext().getOrElse { return }
        if (current.canUseReadyRoute()) target.loadOlder().getOrElse { return }
    }

    fun onImagePicked(uri: Uri, clearId: String?) {
        val latestClear = state.value.composer.attachmentMenu.clearId
        if (latestClear == null || latestClear == clearId) importImageAttachment(uri)
    }

    fun onCameraResult(path: String, photoTaken: Boolean, clearId: String?) {
        val latestClear = state.value.composer.attachmentMenu.clearId
        releaseCameraCapture(path)
        if (photoTaken && (latestClear == null || latestClear == clearId)) {
            importImageAttachment(cameraCaptures.capturedImage(path), path)
        } else cameraCaptures.discard(path)
    }

    @MainThread
    fun prepareCameraCapture(): CameraCaptureTarget? {
        if (internal.value.attachmentWork.pendingCameraPath != null) return null
        val (path, uri) = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        updateState { it.copy(attachmentWork = it.attachmentWork.copy(pendingCameraPath = path)) }
        return CameraCaptureTarget(path, uri, state.value.composer.attachmentMenu.clearId)
    }

    @MainThread
    fun restoreCameraCapture(path: String, clearId: String?) {
        val current = internal.value
        val menu = current.ui.composer.attachmentMenu
        val pendingCameraPath = current.attachmentWork.pendingCameraPath
        if (pendingCameraPath == path) return
        if (pendingCameraPath != null || (menu.clearId != null && menu.clearId != clearId)) {
            cameraCaptures.discard(path)
            return
        }
        updateState { it.copy(attachmentWork = it.attachmentWork.copy(pendingCameraPath = path)) }
    }

    fun onImagePickerLaunchFailed(message: String?) = showAttachmentError(message ?: "Could not open the image picker.")

    fun onCameraLaunchFailed(path: String, message: String?) {
        releaseCameraCapture(path)
        cameraCaptures.discard(path)
        showAttachmentError(message ?: "Could not open the camera.")
    }

    private fun releaseCameraCapture(path: String) {
        updateState { current ->
            val work = current.attachmentWork
            if (work.pendingCameraPath == path) current.copy(attachmentWork = work.copy(pendingCameraPath = null)) else current
        }
    }

    fun onChatContentShown() {
        updateState { it.copy(attachmentWork = it.attachmentWork.copy(active = true)) }
    }

    fun onChatContentDisposed(discardDraft: Boolean = false, recreatingActivity: Boolean = false) {
        if (recreatingActivity && !discardDraft) return
        val previous = getAndUpdateState { current ->
            val composer = current.ui.composer
            current.copy(
                ui = current.ui.copy(composer = composer.copy(
                    attachmentMenu = ChatAttachmentMenuState(clearId = composer.attachmentMenu.clearId),
                    dictation = composer.dictation.copy(transcript = null),
                )),
                attachmentWork = current.attachmentWork.copy(active = false, pendingCameraPath = null),
            )
        }
        previous.attachmentWork.pendingCameraPath?.let(cameraCaptures::discard)
        if (discardDraft) saveDraft(ChatDraftState())
        dictationSession.cancel()
    }

    private fun showAttachmentError(message: String) {
        updateState { it.withAttachmentMenu(it.ui.composer.attachmentMenu.copy(error = message)) }
    }

    private suspend fun importSessionImage(uri: Uri): Result<ChatImage, String> {
        val session = projectSession().getOrElse { return Result.Failure(it) }
        val sessionState = session.state.value
        if (sessionState.availability != SessionAvailability.Open) return Result.Failure("The conversation is unavailable.")
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            images.import(sessionState.id, uri)
        } finally {
            projectLock.releaseProjectChange(reservation)
        }
    }

    private fun importImageAttachment(uri: Uri, temporaryCameraPath: String? = null) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val started = updateState { current ->
                val work = current.attachmentWork
                if (work.active) current.withAttachmentMenu(
                    current.ui.composer.attachmentMenu.copy(isImporting = true, error = null),
                    work.copy(importRevision = work.importRevision + 1),
                ) else current
            }
            if (!started.attachmentWork.active) {
                temporaryCameraPath?.let(cameraCaptures::discard)
                return@launch
            }
            val revision = started.attachmentWork.importRevision
            try {
                coroutineScope {
                    val cancelWhenReplaced = launch(start = CoroutineStart.UNDISPATCHED) {
                        internal.first { !it.isImporting(revision) }
                        this@coroutineScope.cancel()
                    }
                    try {
                        ensureActive()
                        val result = importSessionImage(uri)
                        ensureActive()
                        if (internal.value.isImporting(revision)) {
                            when (result) {
                                is Result.Success -> addAttachment(result.value)
                                is Result.Failure -> showAttachmentError(result.error)
                            }
                        }
                    } finally {
                        cancelWhenReplaced.cancel()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (internal.value.isImporting(revision)) {
                    showAttachmentError(failure.message ?: "Could not attach the image.")
                }
            } finally {
                temporaryCameraPath?.let(cameraCaptures::discard)
                updateState { current ->
                    if (current.isImporting(revision)) {
                        current.withAttachmentMenu(current.ui.composer.attachmentMenu.copy(isImporting = false))
                    } else current
                }
            }
        }
    }

    fun editPrompt(text: String) = saveDraft(internal.value.ui.composer.draft.copy(text = text))

    fun removeAttachment(image: ChatImage) {
        val current = internal.value.ui.composer.draft
        saveDraft(current.copy(attachments = current.attachments.filterNot { it.path == image.path }))
    }

    private fun addAttachment(image: ChatImage) {
        val current = internal.value.ui.composer.draft
        saveDraft(current.copy(attachments = current.attachments + image))
    }

    private fun saveDraft(next: ChatDraftState, restorationId: String? = null) {
        if (internal.value.ui.composer.draft == next) return
        saveDraftSnapshot(next)
        updateState { current ->
            current.copy(
                ui = current.ui.copy(composer = current.ui.composer.copy(draft = next, draftRestorationId = restorationId)),
                draftRecovery = current.draftRecovery.afterEdit(),
                draftRevision = current.draftRevision + 1,
            )
        }
    }

    private fun clearMatchingDraft(revision: Long) {
        val empty = ChatDraftState()
        var cleared = false
        updateState { current ->
            if (current.draftRevision != revision) current
            else {
                cleared = true
                current.copy(
                    ui = current.ui.copy(composer = current.ui.composer.copy(draft = empty, draftRestorationId = null)),
                    draftRevision = revision + 1,
                )
            }
        }
        if (cleared) saveDraftSnapshot(empty)
    }

    private fun saveDraftSnapshot(next: ChatDraftState) {
        savedStateHandle["prompt"] = next.text
        savedStateHandle["attachments"] = ArrayList(next.attachments.flatMap { listOf(it.path, it.mimeType) })
    }

    private fun canDictateNow(): Boolean = commandContext().map { it.second.canDictateChatPrompt() }.getOrElse { false }

    private fun isDictating(): Boolean =
        dictationSession.state.value.phase != DictationPhase.Idle || state.value.composer.dictation.transcript != null

    fun toggleDictation() {
        if (!canDictateNow() || state.value.composer.dictation.transcript != null) return
        dictationSession.setEnabled(true)
        dictationSession.toggle(androidMicrophonePermission.granted())
    }

    fun setDictationResumed(resumed: Boolean) {
        dictationSession.setEnabled(canDictateNow())
        dictationSession.setResumed(resumed)
        if (!resumed) updateState { current ->
            current.copy(ui = current.ui.copy(composer = current.ui.composer.copy(dictation = current.ui.composer.dictation.copy(transcript = null))))
        }
    }

    fun applyDictation(id: String, expectedText: String, text: String): Boolean {
        val composer = state.value.composer
        if (composer.dictation.transcript?.id != id || composer.draft.text != expectedText) return false
        val allowed = dictationSession.consumeTranscript(id) && canDictateNow()
        val draft = if (allowed) composer.draft.copy(text = text) else composer.draft
        val changed = draft != composer.draft
        if (changed) saveDraftSnapshot(draft)
        updateState { current ->
            current.copy(
                ui = current.ui.copy(composer = current.ui.composer.copy(
                    draft = draft,
                    dictation = current.ui.composer.dictation.copy(transcript = null),
                )),
                draftRecovery = if (changed) current.draftRecovery.afterEdit() else current.draftRecovery,
                draftRevision = if (changed) current.draftRevision + 1 else current.draftRevision,
            )
        }
        return allowed
    }

    suspend fun submit(): Boolean = dispatchDraft(
        adjustCount = { requests, delta -> requests.copy(sendsInFlight = requests.sendsInFlight + delta) },
        canDispatch = ChatUiState::canSubmitPrompt,
        action = { session, prompt -> session.send(prompt) },
    )

    suspend fun steer(): Boolean = dispatchDraft(
        adjustCount = { requests, delta -> requests.copy(steersInFlight = requests.steersInFlight + delta) },
        canDispatch = ChatUiState::canSteerPrompt,
        action = { session, prompt -> session.steer(prompt) },
    )

    private suspend fun dispatchDraft(
        adjustCount: (ChatRequestsState, Int) -> ChatRequestsState,
        canDispatch: (ChatUiState) -> Boolean,
        action: suspend (ProjectSession, ChatPrompt) -> Result<Unit, String>,
    ): Boolean {
        val snapshot = internal.value
        val submitted = snapshot.ui.composer.draft
        val revision = snapshot.draftRevision
        updateState { it.copy(ui = it.ui.copy(requests = adjustCount(it.ui.requests, 1))) }
        try {
            draftCommands.lock()
            try {
                val (target, current) = commandContext().getOrElse { return false }
                if (internal.value.draftRevision != revision || !canDispatch(current) || isDictating()) return false
                val prompt = ChatPrompt(submitted.text, submitted.attachments.toList())
                val previousRejection = target.state.value.chat.rejectedPrompt
                updateState { it.copy(ui = it.ui.copy(requests = it.ui.requests.copy(error = null)), draftRecovery = DraftRecovery.Submitted(prompt)) }
                if (!recordResult(action(target, prompt))) return false
                val rejected = target.state.value.chat.rejectedPrompt
                if (rejected === previousRejection || rejected != prompt) clearMatchingDraft(revision)
                return true
            } finally {
                draftCommands.unlock()
            }
        } finally {
            updateState { it.copy(ui = it.ui.copy(requests = adjustCount(it.ui.requests, -1))) }
        }
    }

    private fun recordResult(result: Result<*, String>): Boolean = when (result) {
        is Result.Success -> true
        is Result.Failure -> {
            updateState { it.copy(ui = it.ui.copy(requests = it.ui.requests.copy(error = result.error))) }
            false
        }
    }

    fun stop() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val (target, current) = commandContext().getOrElse { return@launch }
            if (!current.canStopConversation()) return@launch
            updateState {
                it.copy(ui = it.ui.copy(requests = it.ui.requests.copy(stopRequestsInFlight = it.ui.requests.stopRequestsInFlight + 1, error = null)))
            }
            try {
                recordResult(target.control(ChatControl.Stop))
            } finally {
                updateState {
                    it.copy(ui = it.ui.copy(requests = it.ui.requests.copy(stopRequestsInFlight = it.ui.requests.stopRequestsInFlight - 1)))
                }
            }
        }
    }

    fun clearChat() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (isDictating()) return@launch
            val revision = internal.value.draftRevision
            updateState { it.copy(ui = it.ui.copy(requests = it.ui.requests.copy(clearsInFlight = it.ui.requests.clearsInFlight + 1))) }
            try {
                draftCommands.lock()
                try {
                    val (target, current) = commandContext().getOrElse { return@launch }
                    if (!current.canClearConversation() || isDictating()) return@launch
                    updateState { it.copy(ui = it.ui.copy(requests = it.ui.requests.copy(error = null))) }
                    if (!recordResult(target.control(ChatControl.Clear))) return@launch
                    clearMatchingDraft(revision)
                    val clearId = UUID.randomUUID().toString()
                    val previous = getAndUpdateState {
                        it.withAttachmentMenu(ChatAttachmentMenuState(clearId = clearId), it.attachmentWork.copy(pendingCameraPath = null))
                            .copy(draftRecovery = it.draftRecovery.afterEdit())
                    }
                    previous.attachmentWork.pendingCameraPath?.let(cameraCaptures::discard)
                    dictationSession.cancel()
                } finally {
                    draftCommands.unlock()
                }
            } finally {
                updateState { it.copy(ui = it.ui.copy(requests = it.ui.requests.copy(clearsInFlight = it.ui.requests.clearsInFlight - 1))) }
            }
        }
    }

    override fun onCleared() {
        dictationSession.cancel()
        val previous = getAndUpdateState {
            it.withAttachmentMenu(it.ui.composer.attachmentMenu.copy(isImporting = false), it.attachmentWork.copy(active = false, pendingCameraPath = null))
        }
        previous.attachmentWork.pendingCameraPath?.let(cameraCaptures::discard)
    }
}
