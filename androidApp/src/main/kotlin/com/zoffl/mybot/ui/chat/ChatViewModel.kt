package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.annotation.MainThread
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.chat.CachedChatImagePreviews
import com.zoffl.mybot.gateway.chat.ChatImagePresentation
import com.zoffl.mybot.gateway.chat.ChatImageRequest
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatDraftState(val text: String = "", val attachments: List<ChatImage> = emptyList())

data class CameraCaptureTarget(val path: String, val uri: Uri, val clearId: String?)

data class ChatUiState(
    val topBar: ChatTopBarState = ChatTopBarState(),
    val history: ChatHistoryState = ChatHistoryState(),
    val composer: ChatComposerState = ChatComposerState(),
    val context: ChatContextState,
    val requests: ChatRequestsState = ChatRequestsState(),
    val images: Map<ChatImageRequest, ChatImagePresentation> = emptyMap(),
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
    val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
)

data class ChatComposerState(
    val draft: ChatDraftState = ChatDraftState(),
    val attachmentMenu: ChatAttachmentMenuState = ChatAttachmentMenuState(),
    val error: String? = null,
    val rejectedPrompt: ChatPrompt? = null,
    val dictation: ChatDictationUiState = ChatDictationUiState(),
    val draftRestorationId: String? = null,
)

data class ChatDictationUiState(
    val recognition: DictationState = DictationState(),
    val transcript: PendingChatTranscript? = null,
)

data class PendingChatTranscript(val id: String, val text: String)

data class ChatAttachmentMenuState(
    val imageImport: ChatAttachmentImport = ChatAttachmentImport.Inactive,
    val error: String? = null,
    val clearId: String? = null,
    val pendingCameraPath: String? = null,
)

sealed interface ChatAttachmentImport {
    data object Inactive : ChatAttachmentImport
    data object Idle : ChatAttachmentImport
    data class Importing(val id: String) : ChatAttachmentImport
}

data class ChatContextState(
    val cwd: String,
    val routeId: String,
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

private fun ChatUiState.hasActiveImport(): Boolean = composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing

private fun ChatUiState.canEnqueueDraftPrompt(): Boolean = canUseReadyRoute() && context.availability == SessionAvailability.Open &&
    context.pendingControl == null && !hasActiveImport() &&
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
    !context.agentBusy && !history.loadingHistory && context.scheduledRuns == 0 && !hasActiveImport()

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
        requests.stopRequestsInFlight == 0 && context.pendingControl == null && !hasActiveImport()

data class ChatRouteState(
    val cwd: String? = null,
    val isOpeningProject: Boolean = true,
    val setupRequired: Boolean = false,
    val error: String? = null,
    val routeId: String,
)

class ChatRouteViewModel(
    savedState: SavedStateHandle,
    routes: ChatRouteRegistry,
) : ViewModel() {
    private val routeId: String = savedState.get<String>("route-id")
        ?: UUID.randomUUID().toString().also { savedState["route-id"] = it }
    private val route = routes.create(routeId, savedState, viewModelScope)
    val state: StateFlow<ChatRouteState> = route.state

    fun resume() = route.resume()
}

data class ProjectChatLaunch(val cwd: String, val routeId: String)

private data class ChatObservation(
    val session: ProjectSessionState,
    val projects: ProjectChatsState,
    val route: ChatRouteState,
    val setupReady: Boolean,
    val timeline: ChatTimelineState? = null,
)

private fun ChatUiState.withObservation(observation: ChatObservation): ChatUiState {
    val (session, projects, route, setupReady, timeline) = observation
    val conversation = session.chat
    val routeAccess = when {
        route.isOpeningProject -> ChatRouteAccess.Opening
        projects.chat.cwd != context.cwd -> ChatRouteAccess.Unavailable
        setupReady && !route.setupRequired -> ChatRouteAccess.Ready
        else -> ChatRouteAccess.ControlsOnly
    }
    return copy(
        topBar = topBar.copy(
            title = projects.projects.projects.find { it.cwd == context.cwd }?.name ?: "Chat",
            activity = conversation.activity,
            activityMessage = conversation.activityMessage,
            thinkingLevel = conversation.thinkingLevel,
        ),
        history = ChatHistoryState(
            cwd = conversation.cwd,
            phase = conversation.phase,
            timeline = timeline ?: history.timeline,
            historyCursor = conversation.historyCursor,
            hasOlderMessages = conversation.hasOlderMessages,
            loadingHistory = conversation.loadingHistory,
            historyError = conversation.historyError,
        ),
        composer = composer.copy(
            error = conversation.error,
            rejectedPrompt = conversation.rejectedPrompt,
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
        rejectedPrompt = null,
        dictation = ChatDictationUiState(),
    ),
    context = ChatContextState(context.cwd, context.routeId, error = error),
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
    private val imagePreviews: CachedChatImagePreviews,
) : ViewModel() {
    private val mutableState = MutableStateFlow(initialState())
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()
    private val dictationSession = dictationSessions.create()

    init {
        viewModelScope.launch {
            val context = state.value.context
            val (session, route) = chatContext(context.cwd, context.routeId).getOrElse { error ->
                mutableState.update { it.withContextError(error) }
                return@launch
            }
            val conversation = session.state.map { it to chatTimeline(it.chat.messages) }
            combine(conversation, projectChats.state, route.state, setupReadiness.state) { (sessionState, timeline), projectsState, routeState, setup ->
                ChatObservation(sessionState, projectsState, routeState, setup is SetupReady, timeline)
            }.collect { observation ->
                mutableState.update { it.withObservation(observation) }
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
            val session = projectChats.context(state.value.context.cwd).getOrElse { return@launch }
            session.state.map { it.chat.rejectedPrompt }.distinctUntilChanged().collect { rejected ->
                val current = mutableState.value.composer.draft
                if (rejected != null && current.text.isEmpty() && current.attachments.isEmpty()) {
                    saveDraft(ChatDraftState(rejected.text, rejected.images.toList()), UUID.randomUUID().toString())
                }
            }
        }
    }

    private fun initialState(): ChatUiState {
        val cwd = checkNotNull(savedStateHandle.get<String>("cwd"))
        val routeId = checkNotNull(savedStateHandle.get<String>("route-id"))
        val setupReady = setupReadiness.state.value is SetupReady
        val initial = ChatUiState(
            context = ChatContextState(cwd, routeId),
            composer = ChatComposerState(
                draft = ChatDraftState(
                    text = savedStateHandle["prompt"] ?: "",
                    attachments = savedStateHandle.get<ArrayList<String>>("attachments").orEmpty()
                        .chunked(2).map { ChatImage(it[0], it[1]) },
                ),
            ),
        )
        return chatContext(cwd, routeId).map { (session, route) ->
            val sessionState = session.state.value
            initial.withObservation(ChatObservation(sessionState, projectChats.state.value, route.state.value, setupReady,
                chatTimeline(sessionState.chat.messages)))
        }.getOrElse { initial.withContextError(it) }
    }

    private fun chatContext(cwd: String, routeId: String): Result<Pair<ProjectSession, DefaultChatRoute>, String> =
        projectChats.context(cwd).flatMap { session -> chatRouteRegistry[routeId].map { session to it } }

    private fun commandContext(): Result<Pair<ProjectSession, ChatUiState>, String> {
        val current = state.value
        val context = current.context
        return chatContext(context.cwd, context.routeId).map { (session, route) ->
            val observation = ChatObservation(session.state.value, projectChats.state.value, route.state.value, setupReadiness.canProceed())
            session to current.withObservation(observation)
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
        if (state.value.composer.attachmentMenu.pendingCameraPath != null) return null
        val (path, uri) = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        mutableState.update { it.withAttachmentMenu(it.composer.attachmentMenu.copy(pendingCameraPath = path)) }
        return CameraCaptureTarget(path, uri, state.value.composer.attachmentMenu.clearId)
    }

    @MainThread
    fun restoreCameraCapture(path: String, clearId: String?) {
        val menu = state.value.composer.attachmentMenu
        if (menu.pendingCameraPath == path) return
        if (menu.pendingCameraPath != null || (menu.clearId != null && menu.clearId != clearId)) {
            cameraCaptures.discard(path)
            return
        }
        mutableState.update { it.withAttachmentMenu(it.composer.attachmentMenu.copy(pendingCameraPath = path)) }
    }

    fun onImagePickerLaunchFailed(message: String?) = showAttachmentError(message ?: "Could not open the image picker.")

    fun onCameraLaunchFailed(path: String, message: String?) {
        releaseCameraCapture(path)
        cameraCaptures.discard(path)
        showAttachmentError(message ?: "Could not open the camera.")
    }

    private fun releaseCameraCapture(path: String) {
        mutableState.update {
            val menu = it.composer.attachmentMenu
            if (menu.pendingCameraPath == path) it.withAttachmentMenu(menu.copy(pendingCameraPath = null)) else it
        }
    }

    fun onChatContentShown() {
        mutableState.update {
            val menu = it.composer.attachmentMenu
            if (menu.imageImport == ChatAttachmentImport.Inactive) it.withAttachmentMenu(menu.copy(imageImport = ChatAttachmentImport.Idle)) else it
        }
    }

    fun onChatContentDisposed(discardDraft: Boolean = false, recreatingActivity: Boolean = false) {
        if (recreatingActivity && !discardDraft) return
        discardPendingCameraCapture()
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
        state.value.composer.attachmentMenu.pendingCameraPath?.let(cameraCaptures::discard)
    }

    private fun importImageAttachment(uri: Uri, temporaryCameraPath: String? = null) {
        val current = state.value
        if (current.composer.attachmentMenu.imageImport == ChatAttachmentImport.Inactive) {
            temporaryCameraPath?.let(cameraCaptures::discard)
            return
        }
        val importing = ChatAttachmentImport.Importing(UUID.randomUUID().toString())
        mutableState.update { it.withAttachmentMenu(it.composer.attachmentMenu.copy(imageImport = importing, error = null)) }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                coroutineScope {
                    val cancelWhenImportChanges = launch(start = CoroutineStart.UNDISPATCHED) {
                        state.first { it.composer.attachmentMenu.imageImport != importing }
                        this@coroutineScope.cancel()
                    }
                    try {
                        ensureActive()
                        val result = projectChats.context(current.context.cwd).flatMap { it.importImage(uri) }
                        ensureActive()
                        if (state.value.composer.attachmentMenu.imageImport == importing) {
                            when (result) {
                                is Result.Success -> addAttachment(result.value)
                                is Result.Failure -> showAttachmentError(result.error)
                            }
                        }
                    } finally {
                        cancelWhenImportChanges.cancel()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (state.value.composer.attachmentMenu.imageImport == importing) {
                    showAttachmentError(failure.message ?: "Could not attach the image.")
                }
            } finally {
                temporaryCameraPath?.let(cameraCaptures::discard)
                mutableState.update {
                    val menu = it.composer.attachmentMenu
                    if (menu.imageImport == importing) it.withAttachmentMenu(menu.copy(imageImport = ChatAttachmentImport.Idle)) else it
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

    fun imageVisible(request: ChatImageRequest) {
        val previous = mutableState.getAndUpdate {
            if (request in it.images) it
            else it.copy(images = it.images + (request to ChatImagePresentation.Loading))
        }
        if (request in previous.images) return
        viewModelScope.launch {
            val presentation = try {
                imagePreviews.presentation(request).getOrElse { ChatImagePresentation.Failed(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ChatImagePresentation.Failed("Could not load image.")
            }
            mutableState.update { it.copy(images = it.images + (request to presentation)) }
        }
    }

    fun canSubmitNow(): Boolean = !isDictating() && commandContext().map { (_, current) ->
        current.requests.sendsInFlight == 0 && current.canSubmitPrompt()
    }.getOrElse { false }

    suspend fun submit(): Boolean {
        val route = chatRouteRegistry[state.value.context.routeId].getOrElse { return false }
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
        val route = chatRouteRegistry[state.value.context.routeId].getOrElse { return false }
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
            val route = chatRouteRegistry[state.value.context.routeId].getOrElse { return@launch }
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
                    val clearId = UUID.randomUUID().toString()
                    mutableState.update {
                        val menu = it.composer.attachmentMenu
                        val imageImport = if (menu.imageImport is ChatAttachmentImport.Importing) ChatAttachmentImport.Idle else menu.imageImport
                        it.withAttachmentMenu(menu.copy(imageImport = imageImport, error = null, clearId = clearId, pendingCameraPath = null))
                    }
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
        dictationSession.cancel()
        discardPendingCameraCapture()
        mutableState.update {
            it.withAttachmentMenu(it.composer.attachmentMenu.copy(imageImport = ChatAttachmentImport.Inactive, pendingCameraPath = null))
        }
    }
}
