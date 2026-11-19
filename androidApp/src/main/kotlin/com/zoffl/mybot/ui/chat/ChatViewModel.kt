package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.annotation.MainThread
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

data class ChatDraftState(val text: String = "", val attachments: List<ChatImage> = emptyList())

data class CameraCaptureTarget(val path: String, val uri: Uri, val clearId: String?)

data class ChatUiState(
    val topBar: ChatTopBarState = ChatTopBarState(),
    val history: ChatHistoryState = ChatHistoryState(),
    val composer: ChatComposerState = ChatComposerState(),
    val context: ChatContextState = ChatContextState(),
    val requests: ChatRequestsState = ChatRequestsState(),
)

data class ChatTopBarState(
    val title: String = "Chat",
    val activity: PiActivity = PiActivity.Idle,
    val activityMessage: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
)

data class ChatHistoryState(
    val cwd: String? = null,
    val phase: ChatPhase = ChatPhase.Starting,
    val timeline: ChatTimelineState = ChatTimelineState(),
    val pageRevision: Long = 0,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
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
    val transcript: PendingChatTranscript? = null,
)

data class PendingChatTranscript(val id: String, val text: String)

data class ChatAttachmentMenuState(
    val isImporting: Boolean = false,
    val error: String? = null,
    val clearId: String? = null,
)

data class ChatContextState(
    val routeAccess: ChatRouteAccess = ChatRouteAccess.Unavailable,
    val error: String? = null,
    val openingError: String? = null,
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

data class ChatRouteState(
    val cwd: String? = null,
    val isOpeningProject: Boolean = true,
    val setupRequired: Boolean = false,
    val error: String? = null,
)

class ChatRouteViewModel(
    savedState: SavedStateHandle,
    routes: ChatRouteRegistry,
) : ViewModel() {
    private val route = routes.create(savedState.get<String>("project-folder"), viewModelScope)
    val state: StateFlow<ChatRouteState> = route.state

    fun resume() = route.resume()
}

private data class ChatObservation(
    val session: ProjectSessionState,
    val projects: ProjectChatsState,
    val route: ChatRouteState,
    val setupReady: Boolean,
    val timeline: ChatTimelineState? = null,
)

private fun ChatUiState.withObservation(cwd: String, observation: ChatObservation, pageRevision: Long = history.pageRevision): ChatUiState {
    val (session, projects, route, setupReady, timeline) = observation
    val conversation = session.chat
    val routeAccess = when {
        route.isOpeningProject -> ChatRouteAccess.Opening
        projects.chat.cwd != cwd -> ChatRouteAccess.Unavailable
        setupReady && !route.setupRequired -> ChatRouteAccess.Ready
        else -> ChatRouteAccess.ControlsOnly
    }
    return copy(
        topBar = topBar.copy(
            title = projects.projects.projects.find { it.cwd == cwd }?.name ?: "Chat",
            activity = conversation.activity,
            activityMessage = conversation.activityMessage,
            thinkingLevel = conversation.thinkingLevel,
        ),
        history = ChatHistoryState(
            cwd = conversation.cwd,
            phase = conversation.phase,
            timeline = timeline ?: history.timeline,
            pageRevision = pageRevision,
            hasOlderMessages = conversation.hasOlderMessages,
            loadingHistory = conversation.loadingHistory,
            historyError = conversation.historyError,
        ),
        composer = composer.copy(
            error = conversation.error,
            promptRejected = conversation.rejectedPrompt != null,
        ),
        context = context.copy(
            routeAccess = routeAccess,
            error = null,
            openingError = route.error,
            availability = session.availability,
            pendingPrompt = session.pending,
            scheduledRuns = session.scheduled,
            agentBusy = conversation.agentBusy,
            pendingControl = conversation.pendingControl,
        ),
    )
}

private fun ChatUiState.withContextError(error: String): ChatUiState = copy(
    topBar = ChatTopBarState(),
    history = ChatHistoryState(),
    composer = composer.copy(
        error = null,
        promptRejected = false,
        dictation = ChatDictationUiState(),
    ),
    context = ChatContextState(error = error),
)

private fun ChatUiState.withAttachmentMenu(menu: ChatAttachmentMenuState): ChatUiState =
    copy(composer = composer.copy(attachmentMenu = menu))

class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val setupReadiness: SetupReadiness,
    private val chatRouteRegistry: ChatRouteRegistry,
    dictationSessions: DictationSessions,
    private val androidMicrophonePermission: AndroidMicrophonePermission,
    private val cameraCaptures: CameraCaptures,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    private val cwd = checkNotNull(savedStateHandle.get<String>("cwd"))
    private val mutableState = MutableStateFlow(initialState())
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()
    private val dictationSession = dictationSessions.create()
    private var attachmentsActive = false
    private var imageImportJob: Job? = null
    private var pendingCameraPath: String? = null

    init {
        viewModelScope.launch {
            val (session, route) = chatContext().getOrElse { error ->
                mutableState.update { it.withContextError(error) }
                return@launch
            }
            var cursor = session.state.value.chat.historyCursor
            var pageRevision = 0L
            val conversation = session.state.map { it to chatTimeline(it.chat.messages) }
            combine(conversation, projectChats.state, route.state, setupReadiness.state) { (sessionState, timeline), projectsState, routeState, setup ->
                ChatObservation(sessionState, projectsState, routeState, setup is SetupReady, timeline)
            }.collect { observation ->
                val nextCursor = observation.session.chat.historyCursor
                if (nextCursor != cursor) {
                    cursor = nextCursor
                    pageRevision += 1
                }
                val revision = pageRevision
                mutableState.update { it.withObservation(cwd, observation, revision) }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictationSession.transcripts.collect { transcript ->
                if (canDictateNow()) {
                    val result = PendingChatTranscript(UUID.randomUUID().toString(), transcript.text)
                    mutableState.update { current ->
                        val composer = current.composer
                        current.copy(composer = composer.copy(dictation = composer.dictation.copy(transcript = result)))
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
            state.map(ChatUiState::canToggleDictation).distinctUntilChanged().collect(dictationSession::setEnabled)
        }
        viewModelScope.launch {
            val session = projectChats.context(cwd).getOrElse { return@launch }
            session.state.map { it.chat.rejectedPrompt }.distinctUntilChanged().collect { rejected ->
                val current = mutableState.value.composer.draft
                if (rejected != null && current.text.isEmpty() && current.attachments.isEmpty()) {
                    saveDraft(ChatDraftState(rejected.text, rejected.images.toList()), UUID.randomUUID().toString())
                }
            }
        }
    }

    private fun initialState(): ChatUiState {
        val setupReady = setupReadiness.state.value is SetupReady
        val initial = ChatUiState(
            composer = ChatComposerState(
                draft = ChatDraftState(
                    text = savedStateHandle["prompt"] ?: "",
                    attachments = savedStateHandle.get<ArrayList<String>>("attachments").orEmpty()
                        .chunked(2).map { ChatImage(it[0], it[1]) },
                ),
            ),
        )
        return chatContext().map { (session, route) ->
            val sessionState = session.state.value
            initial.withObservation(cwd, ChatObservation(sessionState, projectChats.state.value, route.state.value, setupReady,
                chatTimeline(sessionState.chat.messages)))
        }.getOrElse { initial.withContextError(it) }
    }

    private fun chatContext(): Result<Pair<ProjectSession, DefaultChatRoute>, String> =
        projectChats.context(cwd).flatMap { session -> chatRouteRegistry[projectFolder].map { session to it } }

    private fun commandContext(): Result<Pair<ProjectSession, ChatUiState>, String> {
        val current = state.value
        return chatContext().map { (session, route) ->
            val observation = ChatObservation(session.state.value, projectChats.state.value, route.state.value, setupReadiness.canProceed())
            session to current.withObservation(cwd, observation)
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
        if (pendingCameraPath != null) return null
        val (path, uri) = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        pendingCameraPath = path
        return CameraCaptureTarget(path, uri, state.value.composer.attachmentMenu.clearId)
    }

    @MainThread
    fun restoreCameraCapture(path: String, clearId: String?) {
        val menu = state.value.composer.attachmentMenu
        if (pendingCameraPath == path) return
        if (pendingCameraPath != null || (menu.clearId != null && menu.clearId != clearId)) {
            cameraCaptures.discard(path)
            return
        }
        pendingCameraPath = path
    }

    fun onImagePickerLaunchFailed(message: String?) = showAttachmentError(message ?: "Could not open the image picker.")

    fun onCameraLaunchFailed(path: String, message: String?) {
        releaseCameraCapture(path)
        cameraCaptures.discard(path)
        showAttachmentError(message ?: "Could not open the camera.")
    }

    private fun releaseCameraCapture(path: String) {
        if (pendingCameraPath == path) pendingCameraPath = null
    }

    fun onChatContentShown() {
        attachmentsActive = true
    }

    fun onChatContentDisposed(discardDraft: Boolean = false, recreatingActivity: Boolean = false) {
        if (recreatingActivity && !discardDraft) return
        attachmentsActive = false
        discardPendingCameraCapture()
        cancelImageImport()
        mutableState.update { current ->
            val composer = current.composer
            current.copy(composer = composer.copy(
                attachmentMenu = ChatAttachmentMenuState(clearId = composer.attachmentMenu.clearId),
                dictation = composer.dictation.copy(transcript = null),
            ))
        }
        if (discardDraft) saveDraft(ChatDraftState())
        dictationSession.cancel()
    }

    private fun showAttachmentError(message: String) {
        mutableState.update { it.withAttachmentMenu(it.composer.attachmentMenu.copy(error = message)) }
    }

    private fun discardPendingCameraCapture() {
        val path = pendingCameraPath ?: return
        pendingCameraPath = null
        cameraCaptures.discard(path)
    }

    private fun cancelImageImport() {
        val job = imageImportJob
        imageImportJob = null
        job?.cancel()
    }

    private fun importImageAttachment(uri: Uri, temporaryCameraPath: String? = null) {
        if (!attachmentsActive) {
            temporaryCameraPath?.let(cameraCaptures::discard)
            return
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val job = coroutineContext.job
            val previous = imageImportJob
            imageImportJob = job
            previous?.cancel()
            mutableState.update { it.withAttachmentMenu(it.composer.attachmentMenu.copy(isImporting = true, error = null)) }
            try {
                ensureActive()
                val result = projectChats.context(cwd).flatMap { it.importImage(uri) }
                ensureActive()
                if (imageImportJob === job) {
                    when (result) {
                        is Result.Success -> addAttachment(result.value)
                        is Result.Failure -> showAttachmentError(result.error)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (imageImportJob === job) {
                    showAttachmentError(failure.message ?: "Could not attach the image.")
                }
            } finally {
                temporaryCameraPath?.let(cameraCaptures::discard)
                if (imageImportJob === job) {
                    imageImportJob = null
                    mutableState.update { it.withAttachmentMenu(it.composer.attachmentMenu.copy(isImporting = false)) }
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
        persistDraft(next)
        mutableState.update { it.copy(composer = it.composer.copy(draft = next, draftRestorationId = restorationId)) }
    }

    private fun persistDraft(next: ChatDraftState) {
        savedStateHandle["prompt"] = next.text
        savedStateHandle["attachments"] = ArrayList(next.attachments.flatMap { listOf(it.path, it.mimeType) })
    }

    private fun clearDraftIfCurrent(snapshot: ChatDraftState) {
        if (mutableState.value.composer.draft === snapshot) saveDraft(ChatDraftState())
    }

    private fun canDictateNow(): Boolean = commandContext().map { it.second.canDictateChatPrompt() }.getOrElse { false }

    private fun isDictating(): Boolean =
        dictationSession.state.value.phase != DictationPhase.Idle || state.value.composer.dictation.transcript != null

    fun toggleDictation() {
        val enabled = canDictateNow() && state.value.composer.dictation.transcript == null
        dictationSession.setEnabled(enabled)
        if (!enabled) return
        dictationSession.toggle(androidMicrophonePermission.granted())
    }

    fun setDictationResumed(resumed: Boolean) {
        dictationSession.setEnabled(canDictateNow() && state.value.composer.dictation.transcript == null)
        dictationSession.setResumed(resumed)
    }

    fun applyDictation(id: String, expectedText: String, text: String): Boolean {
        val composer = state.value.composer
        if (composer.dictation.transcript?.id != id || composer.draft.text != expectedText) return false
        val allowed = canDictateNow()
        val draft = if (allowed) composer.draft.copy(text = text) else composer.draft
        if (draft != composer.draft) persistDraft(draft)
        mutableState.update { current ->
            current.copy(composer = current.composer.copy(
                draft = draft,
                dictation = current.composer.dictation.copy(transcript = null),
            ))
        }
        return allowed
    }

    fun canSubmitNow(): Boolean = !isDictating() && commandContext().map { (_, current) ->
        current.requests.sendsInFlight == 0 && current.canSubmitPrompt()
    }.getOrElse { false }

    suspend fun submit(): Boolean {
        val route = chatRouteRegistry[projectFolder].getOrElse { return false }
        val submitted = mutableState.value.composer.draft
        mutableState.update { it.copy(requests = it.requests.copy(sendsInFlight = it.requests.sendsInFlight + 1)) }
        try {
            route.acquireDraftCommand()
            try {
                val (target, current) = commandContext().getOrElse { return false }
                if (current.composer.draft !== submitted || !current.canSubmitPrompt() || isDictating()) return false
                mutableState.update { it.copy(requests = it.requests.copy(error = null)) }
                val previousRejection = target.state.value.chat.rejectedPrompt
                val result = target.send(ChatPrompt(submitted.text, submitted.attachments))
                return finishDraftSubmission(target, submitted, previousRejection, result)
            } finally {
                route.releaseDraftCommand()
            }
        } finally {
            mutableState.update { it.copy(requests = it.requests.copy(sendsInFlight = it.requests.sendsInFlight - 1)) }
        }
    }

    suspend fun steer(): Boolean {
        val route = chatRouteRegistry[projectFolder].getOrElse { return false }
        val submitted = mutableState.value.composer.draft
        mutableState.update { it.copy(requests = it.requests.copy(steersInFlight = it.requests.steersInFlight + 1)) }
        try {
            route.acquireDraftCommand()
            try {
                val (target, current) = commandContext().getOrElse { return false }
                if (current.composer.draft !== submitted || !current.canSteerPrompt() || isDictating()) return false
                mutableState.update { it.copy(requests = it.requests.copy(error = null)) }
                val previousRejection = target.state.value.chat.rejectedPrompt
                val result = target.steer(ChatPrompt(submitted.text, submitted.attachments))
                return finishDraftSubmission(target, submitted, previousRejection, result)
            } finally {
                route.releaseDraftCommand()
            }
        } finally {
            mutableState.update { it.copy(requests = it.requests.copy(steersInFlight = it.requests.steersInFlight - 1)) }
        }
    }

    private fun finishDraftSubmission(
        target: ProjectSession,
        submitted: ChatDraftState,
        previousRejection: ChatPrompt?,
        result: Result<Unit, String>,
    ): Boolean {
        if (!recordResult(result)) return false
        val prompt = ChatPrompt(submitted.text, submitted.attachments)
        val rejection = target.state.value.chat.rejectedPrompt
        if (rejection === previousRejection || rejection != prompt) clearDraftIfCurrent(submitted)
        return true
    }

    private fun recordResult(result: Result<Unit, String>): Boolean = when (result) {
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
            val route = chatRouteRegistry[projectFolder].getOrElse { return@launch }
            val original = mutableState.value.composer.draft
            mutableState.update { it.copy(requests = it.requests.copy(clearsInFlight = it.requests.clearsInFlight + 1)) }
            try {
                route.acquireDraftCommand()
                try {
                    val (target, current) = commandContext().getOrElse { return@launch }
                    if (!current.canClearConversation() || isDictating()) return@launch
                    mutableState.update { it.copy(requests = it.requests.copy(error = null)) }
                    if (!recordResult(target.control(ChatControl.Clear))) return@launch
                    discardPendingCameraCapture()
                    cancelImageImport()
                    val clearId = UUID.randomUUID().toString()
                    mutableState.update { it.withAttachmentMenu(ChatAttachmentMenuState(clearId = clearId)) }
                    dictationSession.cancel()
                    clearDraftIfCurrent(original)
                } finally {
                    route.releaseDraftCommand()
                }
            } finally {
                mutableState.update { it.copy(requests = it.requests.copy(clearsInFlight = it.requests.clearsInFlight - 1)) }
            }
        }
    }

    override fun onCleared() {
        attachmentsActive = false
        dictationSession.cancel()
        discardPendingCameraCapture()
        cancelImageImport()
        mutableState.update {
            it.withAttachmentMenu(it.composer.attachmentMenu.copy(isImporting = false))
        }
    }
}
