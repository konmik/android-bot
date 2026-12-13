package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.CompletedAssistantMessage
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.cwd
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.stateful.speech.DictationPhase
import com.zoffl.mybot.stateful.speech.DictationState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class ChatUiState(
    val topBar: ChatTopBarState = ChatTopBarState(),
    val history: ChatHistoryState = ChatHistoryState(),
    val context: ChatContextState = ChatContextState(),
    val dictation: DictationState = DictationState(),
    val chatError: String? = null,
    val rejectedPrompt: ChatPrompt? = null,
)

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

private fun ChatUiState.canUseReadyRoute(): Boolean = context.routeAccess == ChatRouteAccess.Ready

private fun ChatUiState.dictationInProgress(): Boolean =
    dictation.phase != DictationPhase.Idle || dictation.transcript != null

private fun ChatUiState.canDictate(): Boolean =
    canUseReadyRoute() && history.phase != ChatPhase.Failed && context.pendingControl != ChatControl.Clear

fun ChatUiState.canToggleDictation(): Boolean = canDictate() && dictation.transcript == null

fun ChatUiState.canSend(): Boolean = canUseReadyRoute() && context.availability == SessionAvailability.Open &&
    context.pendingControl == null && context.scheduledRuns == 0 && !context.pendingPrompt &&
    history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) && !dictationInProgress()

fun ChatUiState.canSteer(): Boolean = canUseReadyRoute() && context.availability == SessionAvailability.Open &&
    context.pendingControl == null && history.phase == ChatPhase.Responding && context.agentBusy && !dictationInProgress()

fun ChatUiState.canStop(): Boolean = canUseReadyRoute() && context.availability == SessionAvailability.Open &&
    context.pendingControl == null && history.phase == ChatPhase.Responding

fun ChatUiState.canClear(): Boolean = canUseReadyRoute() && context.availability == SessionAvailability.Open &&
    context.pendingControl == null && history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) &&
    !context.agentBusy && !history.loadingHistory && context.scheduledRuns == 0 && !dictationInProgress()

fun ChatUiState.canAttach(): Boolean =
    context.error == null && context.routeAccess != ChatRouteAccess.Opening && history.cwd != null &&
        history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) &&
        context.pendingControl == null

private sealed interface ChatOpening {
    class Loading(val session: ProjectSession?) : ChatOpening
    class Ready(val session: ProjectSession) : ChatOpening
    data class Failed(val error: String) : ChatOpening
}

private fun openingState(cwd: String): ChatUiState = ChatUiState(
    history = ChatHistoryState(cwd = cwd),
    context = ChatContextState(routeAccess = ChatRouteAccess.Opening, isOpeningProject = true),
)

private fun errorState(cwd: String, error: String): ChatUiState = ChatUiState(
    history = ChatHistoryState(cwd = cwd),
    context = ChatContextState(error = error),
)

private fun chatUiState(
    cwd: String,
    session: ProjectSessionState,
    timeline: ChatTimelineState,
    projects: ProjectChatsState,
    dictation: DictationState,
    isOpeningProject: Boolean,
): ChatUiState {
    val project = projects.projects.projects.find { it.cwd == cwd }
    val conversation = session.chat
    val routeAccess = when {
        isOpeningProject -> ChatRouteAccess.Opening
        projects.chat.cwd != cwd -> ChatRouteAccess.Unavailable
        else -> ChatRouteAccess.Ready
    }
    val canDictate = routeAccess == ChatRouteAccess.Ready &&
        conversation.phase != ChatPhase.Failed &&
        conversation.pendingControl != ChatControl.Clear
    val visibleDictation = if (dictation.transcript != null && !canDictate) {
        dictation.copy(transcript = null)
    } else dictation
    val botDetails = project?.takeIf { session.hasConfirmedEmptyHistory && it.sessionId == session.id }
        ?.let { BotChatDetails(it.cwd, session.botInstructions) }
    return ChatUiState(
        topBar = ChatTopBarState(
            title = project?.name ?: "Chat",
            activity = conversation.activity,
            activityMessage = conversation.activityMessage,
            thinkingLevel = conversation.thinkingLevel,
            modelName = conversation.modelName,
        ),
        history = ChatHistoryState(
            cwd = cwd,
            phase = conversation.phase,
            timeline = timeline,
            pageRevision = conversation.historyPageRevision,
            hasOlderMessages = conversation.hasOlderMessages,
            loadingHistory = conversation.loadingHistory,
            historyError = conversation.historyError,
            completedAssistantMessage = conversation.completedAssistantMessage,
            botDetails = botDetails,
        ),
        context = ChatContextState(
            routeAccess = routeAccess,
            isOpeningProject = isOpeningProject,
            error = null,
            availability = session.availability,
            pendingPrompt = session.pending,
            scheduledRuns = session.scheduled,
            agentBusy = conversation.agentBusy,
            pendingControl = conversation.pendingControl,
        ),
        dictation = visibleDictation,
        chatError = conversation.error,
        rejectedPrompt = conversation.rejectedPrompt,
    )
}

class ChatViewModel(
    savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val dictation: Dictation,
    private val cameraCaptures: CameraCaptures,
    private val images: StoredChatImages,
    private val projectLock: ProjectLock,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    private val cwd: String = projectFolder?.let { "/projects/$it" } ?: OPEN_CHAT_CWD
    private val initialSession = projectChats.context(cwd).getOrElse { null }
    private var opening: ChatOpening = ChatOpening.Loading(initialSession)
    private var sessionObserver: Job? = null
    private val mutableState = MutableStateFlow(initialUiState(initialSession))
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()

    init {
        initialSession?.let { startObserving(it, isOpeningProject = true) }
        viewModelScope.launch { openChat() }
        viewModelScope.launch {
            state.map(ChatUiState::canDictate).distinctUntilChanged().collect(dictation::setEnabled)
        }
    }

    private fun snapshot(session: ProjectSession, isOpeningProject: Boolean): ChatUiState {
        val sessionState = session.state.value
        return chatUiState(
            cwd = cwd,
            session = sessionState,
            timeline = chatTimeline(sessionState.chat.messages),
            projects = projectChats.state.value,
            dictation = dictation.state.value,
            isOpeningProject = isOpeningProject,
        )
    }

    private fun initialUiState(session: ProjectSession?): ChatUiState =
        session?.let { snapshot(it, isOpeningProject = true) } ?: openingState(cwd)

    private fun startObserving(session: ProjectSession, isOpeningProject: Boolean) {
        sessionObserver?.cancel()
        sessionObserver = viewModelScope.launch {
            observeSession(session, isOpeningProject).collect { mutableState.value = it }
        }
    }

    private fun observeSession(session: ProjectSession, isOpeningProject: Boolean): Flow<ChatUiState> {
        val conversation = session.state.map { it to chatTimeline(it.chat.messages) }
        return combine(conversation, projectChats.state, dictation.state) { (sessionState, timeline), projects, dictationState ->
            chatUiState(cwd, sessionState, timeline, projects, dictationState, isOpeningProject)
        }
    }

    private fun failOpening(error: String) {
        sessionObserver?.cancel()
        sessionObserver = null
        opening = ChatOpening.Failed(error)
        mutableState.value = errorState(cwd, error)
    }

    private suspend fun openChat() {
        try {
            projectChats.select(projectFolder).getOrElse { error ->
                currentCoroutineContext().ensureActive()
                failOpening(error)
                return
            }
            currentCoroutineContext().ensureActive()
            val session = projectChats.context(cwd).getOrElse { error ->
                failOpening(error)
                return
            }
            opening = ChatOpening.Ready(session)
            mutableState.value = snapshot(session, isOpeningProject = false)
            startObserving(session, isOpeningProject = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            failOpening(error.message ?: "Could not open the project.")
        }
    }

    private fun activeSession(): Result<ProjectSession, String> = when (val stage = opening) {
        is ChatOpening.Failed -> Result.Failure(stage.error)
        is ChatOpening.Ready -> Result.Success(stage.session)
        is ChatOpening.Loading -> stage.session?.let { Result.Success(it) } ?: projectChats.context(cwd)
    }

    private fun commandContext(): Result<Pair<ProjectSession, ChatUiState>, String> {
        val stage = opening
        if (stage is ChatOpening.Failed) return Result.Failure(stage.error)
        val session = activeSession().getOrElse { return Result.Failure(it) }
        val snapshot = chatUiState(
            cwd = cwd,
            session = session.state.value,
            timeline = state.value.history.timeline,
            projects = projectChats.state.value,
            dictation = dictation.state.value,
            isOpeningProject = stage is ChatOpening.Loading,
        )
        return Result.Success(session to snapshot)
    }

    suspend fun loadOlder(): Result<Unit, String> {
        val (target, current) = commandContext().getOrElse { return Result.Failure(it) }
        if (!current.canUseReadyRoute()) return Result.Failure("The conversation is unavailable.")
        return target.loadOlder()
    }

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure("Enter a message or attach an image.")
        val (target, current) = commandContext().getOrElse { return Result.Failure(it) }
        if (!current.canSend()) return Result.Failure("The conversation is not ready for a message.")
        return target.send(prompt)
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure("Enter a message or attach an image.")
        val (target, current) = commandContext().getOrElse { return Result.Failure(it) }
        if (!current.canSteer()) return Result.Failure("The conversation cannot be steered now.")
        return target.steer(prompt)
    }

    suspend fun stop(): Result<Unit, String> {
        val (target, current) = commandContext().getOrElse { return Result.Failure(it) }
        if (!current.canStop()) return Result.Failure("The chat control is unavailable.")
        return target.control(ChatControl.Stop)
    }

    suspend fun clearChat(): Result<Unit, String> {
        val (target, current) = commandContext().getOrElse { return Result.Failure(it) }
        if (!current.canClear()) return Result.Failure("The chat control is unavailable.")
        val result = target.control(ChatControl.Clear)
        if (result is Result.Success) dictation.cancel()
        return result
    }

    fun createCameraCapture(): Result<PreparedCameraCapture, String> = cameraCaptures.create()

    fun discardCameraCapture(path: String) = cameraCaptures.discard(path)

    suspend fun importAttachment(uri: Uri): Result<ChatImage, String> {
        val session = activeSession().getOrElse { return Result.Failure(it) }
        val sessionState = session.state.value
        if (sessionState.availability != SessionAvailability.Open) return Result.Failure("The conversation is unavailable.")
        val reservation = projectLock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            images.import(sessionState.id, uri)
        } finally {
            projectLock.releaseProjectChange(reservation)
        }
    }

    suspend fun importCameraCapture(path: String): Result<ChatImage, String> = try {
        importAttachment(cameraCaptures.capturedImage(path))
    } finally {
        cameraCaptures.discard(path)
    }

    fun toggleDictation() {
        val (_, current) = commandContext().getOrElse { return }
        if (!current.canToggleDictation()) return
        dictation.setEnabled(true)
        dictation.toggle()
    }

    fun setDictationResumed(resumed: Boolean) {
        val enabled = commandContext().map { it.second.canDictate() }.getOrElse { false }
        dictation.setEnabled(enabled)
        dictation.setResumed(resumed)
    }

    fun consumeDictation(id: String): Boolean {
        val (_, current) = commandContext().getOrElse { return false }
        if (current.dictation.transcript?.id != id) return false
        return dictation.consumeTranscript(id) && current.canDictate()
    }

    fun cancelDictation() {
        dictation.cancel()
    }

    override fun onCleared() {
        dictation.cancel()
    }
}
