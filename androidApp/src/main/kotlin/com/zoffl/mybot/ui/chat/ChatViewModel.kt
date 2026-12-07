package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.annotation.MainThread
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.CompletedAssistantMessage
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.RetainedChatDraft
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

data class ChatDraftState(val text: String = "", val attachments: List<ChatImage> = emptyList())

data class CameraCaptureTarget(val path: String, val uri: Uri, val clearId: String?)

sealed interface ChatUiState {
    val topBar: ChatTopBarState
    val history: ChatHistoryState
    val composer: ChatComposerState
    val context: ChatContextState
    val requests: ChatRequestsState
}

private data class ChatViewModelState(
    override val topBar: ChatTopBarState = ChatTopBarState(),
    override val history: ChatHistoryState = ChatHistoryState(),
    override val composer: ChatComposerState = ChatComposerState(),
    override val context: ChatContextState = ChatContextState(),
    override val requests: ChatRequestsState = ChatRequestsState(),
    val attachmentWork: AttachmentWork = AttachmentWork(),
    val draftRecovery: DraftRecovery = DraftRecovery.Available,
    val retainedDraft: RetainedChatDraft? = null,
    val emptyBotHistory: EmptyBotHistory? = null,
    val emptyHistoryGeneration: Long = 0,
) : ChatUiState

private data class EmptyBotHistory(
    val project: Project,
    val revision: Long,
    val generation: Long,
)

private sealed interface DraftRecovery {
    data object Available : DraftRecovery
    data class Submitted(val prompt: ChatPrompt, val edited: Boolean = false) : DraftRecovery

    fun accepts(prompt: ChatPrompt): Boolean = when (this) {
        Available -> true
        is Submitted -> !edited && this.prompt == prompt
    }

    fun afterEdit(): DraftRecovery = when (this) {
        Available -> this
        is Submitted -> copy(edited = true)
    }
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
    val setupRequired: Boolean = false,
    val error: String? = null,
    val availability: SessionAvailability? = null,
    val pendingPrompt: Boolean = false,
    val scheduledRuns: Int = 0,
    val agentBusy: Boolean = false,
    val pendingControl: ChatControl? = null,
)

enum class ChatRouteAccess { Unavailable, Opening, ControlsOnly, Ready }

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
    context.routeAccess in setOf(ChatRouteAccess.Ready, ChatRouteAccess.ControlsOnly) &&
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
    val setupReady: Boolean,
    val timeline: ChatTimelineState? = null,
)

private fun ChatViewModelState.withObservation(observation: ChatObservation): ChatViewModelState {
    val (session, projects, setupReady, timeline) = observation
    val cwd = history.cwd
    val project = projects.projects.projects.find { it.cwd == cwd }
    val conversation = session.chat
    val confirmedEmptyBot = project?.takeIf { session.hasConfirmedEmptyHistory && it.sessionId == session.id }
    val nextEmptyHistory = confirmedEmptyBot?.let { bot ->
        emptyBotHistory?.takeIf { it.project == bot && it.revision == conversation.historyPageRevision }
            ?: EmptyBotHistory(bot, conversation.historyPageRevision, emptyHistoryGeneration + 1)
    }
    val routeAccess = when {
        context.isOpeningProject -> ChatRouteAccess.Opening
        projects.chat.cwd != cwd -> ChatRouteAccess.Unavailable
        setupReady && !context.setupRequired -> ChatRouteAccess.Ready
        else -> ChatRouteAccess.ControlsOnly
    }
    return copy(
        topBar = topBar.copy(
            title = project?.name ?: "Chat",
            activity = conversation.activity,
            activityMessage = conversation.activityMessage,
            thinkingLevel = conversation.thinkingLevel,
            modelName = conversation.modelName,
        ),
        history = ChatHistoryState(
            cwd = cwd,
            phase = conversation.phase,
            timeline = timeline ?: history.timeline,
            pageRevision = conversation.historyPageRevision,
            hasOlderMessages = conversation.hasOlderMessages,
            loadingHistory = conversation.loadingHistory,
            historyError = conversation.historyError,
            completedAssistantMessage = conversation.completedAssistantMessage,
            botDetails = nextEmptyHistory?.let { emptyHistory ->
                history.botDetails?.takeIf { emptyHistory == emptyBotHistory }
                    ?: BotChatDetails(emptyHistory.project.cwd, null)
            },
        ),
        composer = composer.copy(
            error = conversation.error,
            promptRejected = conversation.rejectedPrompt != null,
        ),
        context = context.copy(
            routeAccess = routeAccess,
            error = null,
            availability = session.availability,
            pendingPrompt = session.pending,
            scheduledRuns = session.scheduled,
            agentBusy = conversation.agentBusy,
            pendingControl = conversation.pendingControl,
        ),
        emptyBotHistory = nextEmptyHistory,
        emptyHistoryGeneration = nextEmptyHistory?.generation ?: emptyHistoryGeneration,
    )
}

private fun ChatViewModelState.withContextError(error: String): ChatViewModelState = copy(
    topBar = ChatTopBarState(),
    history = ChatHistoryState(cwd = history.cwd),
    composer = composer.copy(
        error = null,
        promptRejected = false,
        dictation = ChatDictationUiState(),
    ),
    context = ChatContextState(error = error),
    emptyBotHistory = null,
)

private fun ChatViewModelState.withAttachmentMenu(
    menu: ChatAttachmentMenuState,
    work: AttachmentWork = attachmentWork,
): ChatViewModelState = copy(composer = composer.copy(attachmentMenu = menu), attachmentWork = work)

private fun ChatViewModelState.isImporting(revision: Long): Boolean =
    attachmentWork.importRevision == revision && composer.attachmentMenu.isImporting

private data class AttachmentWork(
    val active: Boolean = false,
    val pendingCameraPath: String? = null,
    val importRevision: Long = 0,
)

class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val setupReadiness: SetupReadiness,
    private val search: StoredWebSearch,
    dictationSessions: DictationSessions,
    private val androidMicrophonePermission: AndroidMicrophonePermission,
    private val cameraCaptures: CameraCaptures,
    private val projectStore: ProjectStore,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    val cwd: String = projectFolder?.let { "/projects/$it" } ?: OPEN_CHAT_CWD
    private val mutableState = MutableStateFlow(initialState())
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()
    private val dictationSession = dictationSessions.create()
    private val draftCommands = Mutex()

    init {
        val opening = viewModelScope.launch { openChat() }
        viewModelScope.launch {
            var setupWasReady = false
            setupReadiness.state.collect { setup ->
                if (setup is SetupReady) setupWasReady = true
                else if (setupWasReady || setup is SetupPartial && setup.permissions.missing.isNotEmpty()) {
                    opening.cancel()
                    mutableState.update { it.copy(context = it.context.copy(
                        isOpeningProject = false, setupRequired = true, routeAccess = ChatRouteAccess.ControlsOnly,
                    )) }
                }
            }
        }
        viewModelScope.launch {
            mutableState.map { it.emptyBotHistory }.distinctUntilChanged().collectLatest { emptyHistory ->
                if (emptyHistory != null) loadBotInstructions(emptyHistory)
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictationSession.transcripts.collect { transcript ->
                if (canDictateNow()) {
                    mutableState.update { current ->
                        val composer = current.composer
                        current.copy(composer = composer.copy(dictation = composer.dictation.copy(transcript = transcript)))
                    }
                }
            }
        }
        viewModelScope.launch {
            dictationSession.state.collect { recognition ->
                mutableState.update { current ->
                    val composer = current.composer
                    current.copy(composer = composer.copy(dictation = composer.dictation.copy(recognition = recognition)))
                }
            }
        }
        viewModelScope.launch {
            state.map(ChatUiState::canDictateChatPrompt).distinctUntilChanged().collect(dictationSession::setEnabled)
        }
    }

    private fun initialState(): ChatViewModelState {
        val savedDraft = ChatPrompt(
            text = savedStateHandle["prompt"] ?: "",
            images = savedStateHandle.get<ArrayList<String>>("attachments").orEmpty()
                .chunked(2).map { ChatImage(it[0], it[1]) },
        )
        val restored = projectSession().getOrElse { null }?.restoreDraft(savedDraft)
        val prompt = restored?.prompt ?: savedDraft
        val draft = ChatDraftState(prompt.text, prompt.images)
        if (prompt != savedDraft) saveDraftSnapshot(draft)
        val initial = ChatViewModelState(
            history = ChatHistoryState(cwd = cwd),
            composer = ChatComposerState(draft = draft),
            context = ChatContextState(routeAccess = ChatRouteAccess.Opening, isOpeningProject = true),
            retainedDraft = restored,
        )
        return projectSession().map { session ->
            val sessionState = session.state.value
            initial.withObservation(ChatObservation(sessionState, projectChats.state.value, setupReadiness.canProceed(),
                chatTimeline(sessionState.chat.messages)))
        }.getOrElse { initial }
    }

    private suspend fun openChat() {
        try {
            val searchSettings = search.load()
            currentCoroutineContext().ensureActive()
            searchSettings.getOrElse { error ->
                mutableState.update { it.withContextError(error) }
                return
            }
            setupReadiness.awaitReady()
            projectChats.select(projectFolder).getOrElse { error ->
                currentCoroutineContext().ensureActive()
                mutableState.update { it.withContextError(error) }
                return
            }
            currentCoroutineContext().ensureActive()
            if (mutableState.value.context.setupRequired) return
            val session = projectSession().getOrElse { error ->
                mutableState.update { it.withContextError(error) }
                return
            }
            val draft = mutableState.value.composer.draft
            val retained = session.restoreDraft(ChatPrompt(draft.text, draft.attachments))
            showRetainedDraft(retained)
            mutableState.update { current ->
                current.copy(context = current.context.copy(isOpeningProject = false)).withObservation(
                    ChatObservation(session.state.value, projectChats.state.value, setupReadiness.canProceed(),
                        chatTimeline(session.state.value.chat.messages)),
                )
            }
            viewModelScope.launch { observeSession(session) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            mutableState.update { it.withContextError(error.message ?: "Could not open the project.") }
        }
    }

    private suspend fun observeSession(session: ProjectSession) = coroutineScope {
        launch {
            var previousRejection: ChatPrompt? = null
            session.state.map { it.draft to it.chat.rejectedPrompt }.distinctUntilChanged().collect { (retained, rejected) ->
                retained?.let(::showRetainedDraft)
                if (rejected == previousRejection) return@collect
                previousRejection = rejected
                val current = mutableState.value
                val draft = current.composer.draft
                if (rejected != null && current.draftRecovery.accepts(rejected) && draft.text.isEmpty() && draft.attachments.isEmpty()) {
                    saveDraft(ChatDraftState(rejected.text, rejected.images.toList()), UUID.randomUUID().toString())
                }
            }
        }
        val conversation = session.state.map { it.copy(draft = null) }.distinctUntilChanged()
            .map { it to chatTimeline(it.chat.messages) }
        combine(conversation, projectChats.state, setupReadiness.state) { (sessionState, timeline), projectsState, setup ->
            ChatObservation(sessionState, projectsState, setup is SetupReady, timeline)
        }.collect { observation ->
            mutableState.update { it.withObservation(observation) }
        }
    }

    private fun projectSession(): Result<ProjectSession, String> = projectChats.context(cwd)

    private fun commandContext(): Result<Pair<ProjectSession, ChatUiState>, String> {
        val current = mutableState.value
        current.context.error?.let { return Result.Failure(it) }
        return projectSession().map { session ->
            val observation = ChatObservation(session.state.value, projectChats.state.value, setupReadiness.canProceed())
            session to current.withObservation(observation)
        }
    }

    private suspend fun loadBotInstructions(emptyHistory: EmptyBotHistory) {
        if (mutableState.value.emptyBotHistory != emptyHistory) return
        val instructions = projectStore.readInstructions(emptyHistory.project)
            .getOrElse { null }?.takeUnless { it.isBlank() }
        currentCoroutineContext().ensureActive()
        mutableState.update { current ->
            if (current.emptyBotHistory != emptyHistory) current
            else current.copy(history = current.history.copy(botDetails = BotChatDetails(emptyHistory.project.cwd, instructions)))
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
        if (mutableState.value.attachmentWork.pendingCameraPath != null) return null
        val (path, uri) = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        mutableState.update { it.copy(attachmentWork = it.attachmentWork.copy(pendingCameraPath = path)) }
        return CameraCaptureTarget(path, uri, state.value.composer.attachmentMenu.clearId)
    }

    @MainThread
    fun restoreCameraCapture(path: String, clearId: String?) {
        val current = mutableState.value
        val menu = current.composer.attachmentMenu
        val pendingCameraPath = current.attachmentWork.pendingCameraPath
        if (pendingCameraPath == path) return
        if (pendingCameraPath != null || (menu.clearId != null && menu.clearId != clearId)) {
            cameraCaptures.discard(path)
            return
        }
        mutableState.update { it.copy(attachmentWork = it.attachmentWork.copy(pendingCameraPath = path)) }
    }

    fun onImagePickerLaunchFailed(message: String?) = showAttachmentError(message ?: "Could not open the image picker.")

    fun onCameraLaunchFailed(path: String, message: String?) {
        releaseCameraCapture(path)
        cameraCaptures.discard(path)
        showAttachmentError(message ?: "Could not open the camera.")
    }

    private fun releaseCameraCapture(path: String) {
        mutableState.update { current ->
            val work = current.attachmentWork
            if (work.pendingCameraPath == path) current.copy(attachmentWork = work.copy(pendingCameraPath = null)) else current
        }
    }

    fun onChatContentShown() {
        mutableState.update { it.copy(attachmentWork = it.attachmentWork.copy(active = true)) }
    }

    fun onChatContentDisposed(discardDraft: Boolean = false, recreatingActivity: Boolean = false) {
        if (recreatingActivity && !discardDraft) return
        val previous = mutableState.getAndUpdate { current ->
            val composer = current.composer
            current.copy(composer = composer.copy(
                attachmentMenu = ChatAttachmentMenuState(clearId = composer.attachmentMenu.clearId),
                dictation = composer.dictation.copy(transcript = null),
            ), attachmentWork = current.attachmentWork.copy(active = false, pendingCameraPath = null))
        }
        previous.attachmentWork.pendingCameraPath?.let(cameraCaptures::discard)
        if (discardDraft) saveDraft(ChatDraftState())
        dictationSession.cancel()
    }

    private fun showAttachmentError(message: String) {
        mutableState.update { it.withAttachmentMenu(it.composer.attachmentMenu.copy(error = message)) }
    }

    private fun importImageAttachment(uri: Uri, temporaryCameraPath: String? = null) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val started = mutableState.updateAndGet { current ->
                val work = current.attachmentWork
                if (work.active) current.withAttachmentMenu(
                    current.composer.attachmentMenu.copy(isImporting = true, error = null),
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
                        mutableState.first { !it.isImporting(revision) }
                        this@coroutineScope.cancel()
                    }
                    try {
                        ensureActive()
                        val result = projectSession().flatMap { it.importImage(uri) }
                        ensureActive()
                        if (mutableState.value.isImporting(revision)) {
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
                if (mutableState.value.isImporting(revision)) {
                    showAttachmentError(failure.message ?: "Could not attach the image.")
                }
            } finally {
                temporaryCameraPath?.let(cameraCaptures::discard)
                mutableState.update { current ->
                    if (current.isImporting(revision)) {
                        current.withAttachmentMenu(current.composer.attachmentMenu.copy(isImporting = false))
                    } else current
                }
            }
        }
    }

    fun editPrompt(text: String) = saveDraft(mutableState.value.composer.draft.copy(text = text))

    fun removeAttachment(image: ChatImage) {
        val current = mutableState.value.composer.draft
        saveDraft(current.copy(attachments = current.attachments.filterNot { it.path == image.path }))
    }

    private fun addAttachment(image: ChatImage) {
        val current = mutableState.value.composer.draft
        saveDraft(current.copy(attachments = current.attachments + image))
    }

    private fun saveDraft(next: ChatDraftState, restorationId: String? = null) {
        if (mutableState.value.composer.draft == next) return
        val retained = persistDraft(next)
        mutableState.update { it.copy(composer = it.composer.copy(draft = next, draftRestorationId = restorationId),
            draftRecovery = it.draftRecovery.afterEdit(), retainedDraft = retained) }
    }

    private fun persistDraft(next: ChatDraftState): RetainedChatDraft? {
        val retained = projectSession().getOrElse { null }?.retainDraft(ChatPrompt(next.text, next.attachments))
        saveDraftSnapshot(next)
        return retained
    }

    private fun showRetainedDraft(retained: RetainedChatDraft) {
        val current = mutableState.value.retainedDraft
        if (current != null && current.revision >= retained.revision) return
        val draft = ChatDraftState(retained.prompt.text, retained.prompt.images)
        saveDraftSnapshot(draft)
        mutableState.update { it.copy(composer = it.composer.copy(draft = draft, draftRestorationId = null), retainedDraft = retained) }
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
        if (!resumed) mutableState.update { current ->
            current.copy(composer = current.composer.copy(dictation = current.composer.dictation.copy(transcript = null)))
        }
    }

    fun applyDictation(id: String, expectedText: String, text: String): Boolean {
        val composer = state.value.composer
        if (composer.dictation.transcript?.id != id || composer.draft.text != expectedText) return false
        val allowed = dictationSession.consumeTranscript(id) && canDictateNow()
        val draft = if (allowed) composer.draft.copy(text = text) else composer.draft
        val retained = if (draft != composer.draft) persistDraft(draft) else mutableState.value.retainedDraft
        mutableState.update { current ->
            current.copy(composer = current.composer.copy(
                draft = draft,
                dictation = current.composer.dictation.copy(transcript = null),
            ), draftRecovery = if (draft != composer.draft) current.draftRecovery.afterEdit() else current.draftRecovery, retainedDraft = retained)
        }
        return allowed
    }

    suspend fun submit(): Boolean {
        val submitted = mutableState.value.retainedDraft ?: return false
        mutableState.update { it.copy(requests = it.requests.copy(sendsInFlight = it.requests.sendsInFlight + 1)) }
        try {
            draftCommands.lock()
            try {
                val (target, current) = commandContext().getOrElse { return false }
                if (mutableState.value.retainedDraft !== submitted || !current.canSubmitPrompt() || isDictating()) return false
                mutableState.update { it.copy(requests = it.requests.copy(error = null), draftRecovery = DraftRecovery.Submitted(submitted.prompt)) }
                return finishDraftSubmission(target.sendDraft(submitted))
            } finally {
                draftCommands.unlock()
            }
        } finally {
            mutableState.update { it.copy(requests = it.requests.copy(sendsInFlight = it.requests.sendsInFlight - 1)) }
        }
    }

    suspend fun steer(): Boolean {
        val submitted = mutableState.value.retainedDraft ?: return false
        mutableState.update { it.copy(requests = it.requests.copy(steersInFlight = it.requests.steersInFlight + 1)) }
        try {
            draftCommands.lock()
            try {
                val (target, current) = commandContext().getOrElse { return false }
                if (mutableState.value.retainedDraft !== submitted || !current.canSteerPrompt() || isDictating()) return false
                mutableState.update { it.copy(requests = it.requests.copy(error = null), draftRecovery = DraftRecovery.Submitted(submitted.prompt)) }
                return finishDraftSubmission(target.steerDraft(submitted))
            } finally {
                draftCommands.unlock()
            }
        } finally {
            mutableState.update { it.copy(requests = it.requests.copy(steersInFlight = it.requests.steersInFlight - 1)) }
        }
    }

    private fun finishDraftSubmission(result: Result<RetainedChatDraft, String>): Boolean {
        if (!recordResult(result)) return false
        if (result is Result.Success) showRetainedDraft(result.value)
        return true
    }

    private fun recordResult(result: Result<*, String>): Boolean = when (result) {
        is Result.Success -> true
        is Result.Failure -> {
            mutableState.update { it.copy(requests = it.requests.copy(error = result.error)) }
            false
        }
    }

    fun stop() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val (target, current) = commandContext().getOrElse { return@launch }
            if (!current.canStopConversation()) return@launch
            mutableState.update {
                it.copy(requests = it.requests.copy(stopRequestsInFlight = it.requests.stopRequestsInFlight + 1, error = null))
            }
            try {
                recordResult(target.control(ChatControl.Stop))
            } finally {
                mutableState.update {
                    it.copy(requests = it.requests.copy(stopRequestsInFlight = it.requests.stopRequestsInFlight - 1))
                }
            }
        }
    }

    fun clearChat() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (isDictating()) return@launch
            val original = mutableState.value.retainedDraft ?: return@launch
            mutableState.update { it.copy(requests = it.requests.copy(clearsInFlight = it.requests.clearsInFlight + 1)) }
            try {
                draftCommands.lock()
                try {
                    val (target, current) = commandContext().getOrElse { return@launch }
                    if (!current.canClearConversation() || isDictating()) return@launch
                    mutableState.update { it.copy(requests = it.requests.copy(error = null)) }
                    if (!finishDraftSubmission(target.clearChatDraft(original))) return@launch
                    val clearId = UUID.randomUUID().toString()
                    val previous = mutableState.getAndUpdate {
                        it.withAttachmentMenu(ChatAttachmentMenuState(clearId = clearId), it.attachmentWork.copy(pendingCameraPath = null))
                            .copy(draftRecovery = it.draftRecovery.afterEdit())
                    }
                    previous.attachmentWork.pendingCameraPath?.let(cameraCaptures::discard)
                    dictationSession.cancel()
                } finally {
                    draftCommands.unlock()
                }
            } finally {
                mutableState.update { it.copy(requests = it.requests.copy(clearsInFlight = it.requests.clearsInFlight - 1)) }
            }
        }
    }

    override fun onCleared() {
        dictationSession.cancel()
        val previous = mutableState.getAndUpdate {
            it.withAttachmentMenu(it.composer.attachmentMenu.copy(isImporting = false), it.attachmentWork.copy(active = false, pendingCameraPath = null))
        }
        previous.attachmentWork.pendingCameraPath?.let(cameraCaptures::discard)
    }
}
