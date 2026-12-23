package com.zoffl.mybot.ui.chat

import android.net.Uri
import android.view.Surface
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.gateway.runtime.ThinkingLevel
import com.zoffl.mybot.stateful.chat.ChatAttachmentStore
import com.zoffl.mybot.stateful.chat.ChatConversationData
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.data
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.device.VirtualScreenPreviewState
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.stateful.speech.DictationState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface ChatContentState {
    data object Loading : ChatContentState
    data object Failed : ChatContentState
    sealed interface Empty : ChatContentState {
        data object General : Empty
        data class Bot(val workingFolder: String, val instructions: String?) : Empty
    }
    data class Messages(val timeline: ChatTimelineState) : ChatContentState
}

data class ChatTopBarState(
    val title: UiText = UiText.Resource(R.string.chat_title_default),
    val modelName: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val showStop: Boolean = false,
    val stopEnabled: Boolean = false,
    val clearEnabled: Boolean = false,
    val scheduledRuns: Int = 0,
    val previewVisible: Boolean = false,
)

data class ChatHistoryState(
    val cwd: String = OPEN_CHAT_CWD,
    val isStarting: Boolean = true,
    val isResponding: Boolean = false,
    val content: ChatContentState = ChatContentState.Loading,
    val pageRevision: Long = 0,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: UiText? = null,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
)

data class ChatComposerState(
    val statusMessage: String? = null,
    val inputEnabled: Boolean = false,
    val sendEnabled: Boolean = false,
    val showSteer: Boolean = false,
    val steerEnabled: Boolean = false,
    val attachEnabled: Boolean = false,
    val dictation: DictationState = DictationState.Idle(),
    val dictationEnabled: Boolean = false,
    val chatError: UiText? = null,
)

sealed interface ChatUiState {
    data class Failed(val cwd: String, val error: UiText) : ChatUiState
    data class Conversation(
        val opening: Boolean,
        val routeReady: Boolean,
        val topBar: ChatTopBarState,
        val history: ChatHistoryState,
        val composer: ChatComposerState,
        val virtualScreenPreview: VirtualScreenPreviewState = VirtualScreenPreviewState.Hidden,
    ) : ChatUiState
}

private sealed interface OpenPhase {
    data object Opening : OpenPhase
    data object Ready : OpenPhase
    data class Failed(val error: UiText) : OpenPhase
}

private data class ChatSources(
    val projects: ProjectChatsState,
    val dictation: DictationState,
    val virtualScreenPreview: VirtualScreenPreviewState,
)

private fun openPhaseOf(state: ChatUiState): OpenPhase = when (state) {
    is ChatUiState.Failed -> OpenPhase.Failed(state.error)
    is ChatUiState.Conversation -> if (state.opening) OpenPhase.Opening else OpenPhase.Ready
}

private data class ChatActionAvailability(
    val routeReady: Boolean,
    val isResponding: Boolean,
    val isStarting: Boolean,
    val isFailed: Boolean,
    val canSend: Boolean,
    val canSteer: Boolean,
    val canStop: Boolean,
    val canClear: Boolean,
    val canAttach: Boolean,
    val canDictate: Boolean,
    val visibleDictation: DictationState,
)

private fun findProject(projects: ProjectChatsState, cwd: String): Project? =
    projects.projects.projects.find { projectCwd(it) == cwd }

private fun isPromptIdleChat(chat: ChatState): Boolean =
    chat is ChatState.NotStarted || chat is ChatState.Starting || chat is ChatState.Ready

private fun isClearableChat(chat: ChatState): Boolean =
    chat is ChatState.NotStarted || chat is ChatState.Ready

private fun isStoppingChat(chat: ChatState): Boolean =
    chat is ChatState.Responding && chat.stopping

private fun hasPendingControl(chat: ChatState): Boolean =
    isStoppingChat(chat) || chat is ChatState.Clearing

private fun isRouteReady(opening: Boolean, session: ProjectSessionState?, activeCwd: String?, cwd: String): Boolean =
    !opening && session != null && activeCwd == cwd

private fun isSessionOpen(session: ProjectSessionState?): Boolean =
    session?.availability == SessionAvailability.Open

private fun isControlReady(routeReady: Boolean, session: ProjectSessionState?, pendingControl: Boolean): Boolean =
    routeReady && !pendingControl && isSessionOpen(session)

private fun canDictateInChat(routeReady: Boolean, chat: ChatState): Boolean =
    routeReady && chat !is ChatState.Failed && chat !is ChatState.Clearing

private fun visibleDictationState(dictation: DictationState, canDictate: Boolean): DictationState {
    if (canDictate || dictation !is DictationState.Idle) return dictation
    return if (dictation.transcript != null) dictation.copy(transcript = null) else dictation
}

private fun hasDictationTranscript(dictation: DictationState): Boolean =
    dictation is DictationState.Idle && dictation.transcript != null

private fun isDictationInProgress(dictation: DictationState): Boolean =
    dictation !is DictationState.Idle || dictation.transcript != null

private fun isDictationEnabled(canDictate: Boolean, visibleDictation: DictationState): Boolean =
    canDictate && !hasDictationTranscript(visibleDictation)

private fun isSessionUnscheduled(session: ProjectSessionState?): Boolean =
    session != null && session.scheduled == 0

private fun isSessionReadyToSend(session: ProjectSessionState?): Boolean =
    session != null && session.scheduled == 0 && !session.pending

private fun canSendPrompt(
    controlReady: Boolean,
    session: ProjectSessionState?,
    chat: ChatState,
    dictationInProgress: Boolean,
): Boolean {
    if (!controlReady || dictationInProgress) return false
    return isSessionReadyToSend(session) && isPromptIdleChat(chat)
}

private fun canSteerPrompt(
    controlReady: Boolean,
    chat: ChatState,
    dictationInProgress: Boolean,
): Boolean {
    if (!controlReady || dictationInProgress) return false
    return chat is ChatState.Responding && chat.data.agentBusy
}

private fun canStopChat(controlReady: Boolean, chat: ChatState): Boolean =
    controlReady && chat is ChatState.Responding

private fun isClearableIdleChat(chat: ChatState): Boolean =
    isClearableChat(chat) && !chat.data.agentBusy && !chat.data.loadingHistory

private fun canClearChat(
    controlReady: Boolean,
    session: ProjectSessionState?,
    chat: ChatState,
    dictationInProgress: Boolean,
): Boolean {
    if (!controlReady || dictationInProgress) return false
    return isSessionUnscheduled(session) && isClearableIdleChat(chat)
}

private fun canAttachImage(
    opening: Boolean,
    session: ProjectSessionState?,
    pendingControl: Boolean,
    chat: ChatState,
): Boolean {
    if (opening || session == null) return false
    return !pendingControl && isPromptIdleChat(chat)
}

private fun chatContentFor(
    cwd: String,
    project: Project?,
    session: ProjectSessionState?,
    data: ChatConversationData,
    isFailed: Boolean,
): ChatContentState {
    val timeline = if (session != null) chatTimeline(data.messages) else ChatTimelineState()
    return when {
        timeline.turns.isNotEmpty() -> ChatContentState.Messages(timeline)
        isFailed -> ChatContentState.Failed
        session == null || !session.hasConfirmedEmptyHistory -> ChatContentState.Loading
        cwd == OPEN_CHAT_CWD -> ChatContentState.Empty.General
        project == null || !session.botInstructionsLoaded -> ChatContentState.Loading
        else -> ChatContentState.Empty.Bot(projectCwd(project), session.botInstructions)
    }
}

private fun isActiveSessionLoaded(cwd: String, projectFolder: String?, projects: ProjectChatsState): Boolean {
    if (projects.projects.selectedFolder != projectFolder) return false
    val session = projects.sessions[cwd] ?: return false
    return session.loaded && session.availability == SessionAvailability.Open && projects.chat.data.cwd == cwd
}

private fun projectTitle(project: Project?): UiText =
    project?.name?.let(UiText::Literal) ?: UiText.Resource(R.string.chat_title_default)

private fun scheduledCount(session: ProjectSessionState?): Int = session?.scheduled ?: 0

private fun chatAvailability(
    opening: Boolean,
    session: ProjectSessionState?,
    activeCwd: String?,
    cwd: String,
    chat: ChatState,
    dictation: DictationState,
): ChatActionAvailability {
    val routeReady = isRouteReady(opening, session, activeCwd, cwd)
    val pendingControl = hasPendingControl(chat)
    val controlReady = isControlReady(routeReady, session, pendingControl)
    val canDictate = canDictateInChat(routeReady, chat)
    val visibleDictation = visibleDictationState(dictation, canDictate)
    val dictationInProgress = isDictationInProgress(visibleDictation)
    return ChatActionAvailability(
        routeReady = routeReady,
        isResponding = chat is ChatState.Responding,
        isStarting = chat is ChatState.Starting,
        isFailed = chat is ChatState.Failed,
        canSend = canSendPrompt(controlReady, session, chat, dictationInProgress),
        canSteer = canSteerPrompt(controlReady, chat, dictationInProgress),
        canStop = canStopChat(controlReady, chat),
        canClear = canClearChat(controlReady, session, chat, dictationInProgress),
        canAttach = canAttachImage(opening, session, pendingControl, chat),
        canDictate = canDictate,
        visibleDictation = visibleDictation,
    )
}

private fun buildTopBarState(
    project: Project?,
    data: ChatConversationData,
    availability: ChatActionAvailability,
    session: ProjectSessionState?,
    virtualScreenPreview: VirtualScreenPreviewState,
): ChatTopBarState = ChatTopBarState(
    title = projectTitle(project),
    modelName = data.modelName,
    thinkingLevel = data.thinkingLevel,
    showStop = availability.isResponding,
    stopEnabled = availability.canStop,
    clearEnabled = availability.canClear,
    scheduledRuns = scheduledCount(session),
    previewVisible = virtualScreenPreview !is VirtualScreenPreviewState.Hidden,
)

private fun buildHistoryState(
    cwd: String,
    project: Project?,
    session: ProjectSessionState?,
    data: ChatConversationData,
    availability: ChatActionAvailability,
): ChatHistoryState = ChatHistoryState(
    cwd = cwd,
    isStarting = availability.isStarting,
    isResponding = availability.isResponding,
    content = chatContentFor(cwd, project, session, data, availability.isFailed),
    pageRevision = data.historyPageRevision,
    hasOlderMessages = data.hasOlderMessages,
    loadingHistory = data.loadingHistory,
    historyError = data.historyError,
    completedAssistantMessage = data.completedAssistantMessage,
)

private fun buildComposerState(
    opening: Boolean,
    data: ChatConversationData,
    availability: ChatActionAvailability,
): ChatComposerState = ChatComposerState(
    statusMessage = data.activityMessage?.takeIf { data.activity != PiActivity.Idle && it.isNotEmpty() },
    inputEnabled = !opening && !availability.isFailed,
    sendEnabled = availability.canSend,
    showSteer = availability.isResponding,
    steerEnabled = availability.canSteer,
    attachEnabled = availability.canAttach,
    dictation = availability.visibleDictation,
    dictationEnabled = isDictationEnabled(availability.canDictate, availability.visibleDictation),
    chatError = data.error,
)

private fun buildConversationState(cwd: String, opening: Boolean, sources: ChatSources): ChatUiState.Conversation {
    val projects = sources.projects
    val session = projects.sessions[cwd]
    val project = findProject(projects, cwd)
    val chat = session?.chat ?: ChatState.Starting()
    val data = chat.data
    val availability = chatAvailability(opening, session, projects.chat.data.cwd, cwd, chat, sources.dictation)
    return ChatUiState.Conversation(
        opening = opening,
        routeReady = availability.routeReady,
        topBar = buildTopBarState(project, data, availability, session, sources.virtualScreenPreview),
        history = buildHistoryState(cwd, project, session, data, availability),
        composer = buildComposerState(opening, data, availability),
        virtualScreenPreview = sources.virtualScreenPreview,
    )
}

private fun buildChatUiState(cwd: String, phase: OpenPhase, sources: ChatSources): ChatUiState {
    if (phase is OpenPhase.Failed) return ChatUiState.Failed(cwd, phase.error)
    return buildConversationState(cwd, phase is OpenPhase.Opening, sources)
}

class ChatViewModel(
    savedStateHandle: SavedStateHandle,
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
            if (isActiveSessionLoaded(cwd, projectFolder, projectChats.state.value)) OpenPhase.Ready else OpenPhase.Opening,
            ChatSources(
                projects = projectChats.state.value,
                dictation = dictation.state.value,
                virtualScreenPreview = virtualScreenPreview.state.value,
            ),
        ),
        reduce = { sources -> buildChatUiState(cwd, openPhaseOf(this), sources) },
        combined = combine(projectChats.state, dictation.state, virtualScreenPreview.state, ::ChatSources),
    )
    val state: StateFlow<ChatUiState> = stateful.state

    val rejectedPrompts: Flow<ChatPrompt> = projectChats.rejectedPrompts.filter { it.first == cwd }.map { it.second }

    init {
        viewModelScope.launch { openChat() }
    }

    private fun publishOpenPhase(phase: OpenPhase) {
        stateful.update {
            buildChatUiState(
                cwd,
                phase,
                ChatSources(
                    projects = projectChats.state.value,
                    dictation = dictation.state.value,
                    virtualScreenPreview = virtualScreenPreview.state.value,
                ),
            )
        }
    }

    private suspend fun openChat() {
        try {
            projectChats.select(projectFolder).getOrElse { error ->
                currentCoroutineContext().ensureActive()
                publishOpenPhase(OpenPhase.Failed(UiText.Literal(error)))
                return
            }
            currentCoroutineContext().ensureActive()
            publishOpenPhase(OpenPhase.Ready)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val fallbackError = if (projectFolder == null) R.string.chat_error_open_chat else R.string.chat_error_open_project
            publishOpenPhase(OpenPhase.Failed(error.message?.let(UiText::Literal) ?: UiText.Resource(fallbackError)))
        }
    }

    suspend fun loadOlder(): Result<Unit, String> = projectChats.loadOlder(cwd)

    suspend fun send(prompt: ChatPrompt): Result<Unit, UiText> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure(UiText.Resource(R.string.chat_error_empty_input))
        return projectChats.send(cwd, prompt).fold(
            onSuccess = { Result.Success(it) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, UiText> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure(UiText.Resource(R.string.chat_error_empty_input))
        return projectChats.steer(cwd, prompt).fold(
            onSuccess = { Result.Success(it) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }

    suspend fun stop(): Result<Unit, String> = projectChats.stop(cwd)

    suspend fun clearChat(): Result<Unit, String> {
        val result = projectChats.clear(cwd)
        if (result is Result.Success) dictation.cancel()
        return result
    }

    suspend fun createCameraCapture(): Result<PreparedCameraCapture, String> = attachments.createCameraCapture()

    suspend fun importAttachment(uri: Uri): Result<ChatImage, String> = attachments.importAttachment(cwd, uri)

    suspend fun importCameraCapture(id: String): Result<ChatImage, String> = attachments.importCameraCapture(cwd, id)

    fun toggleDictation() {
        viewModelScope.launch { dictation.toggle() }
    }

    fun consumeDictation(id: String): Boolean = dictation.consumeTranscript(id)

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
