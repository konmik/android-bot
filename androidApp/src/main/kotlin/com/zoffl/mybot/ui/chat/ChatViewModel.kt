package com.zoffl.mybot.ui.chat

import android.net.Uri
import android.view.Surface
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
import com.zoffl.mybot.stateful.chat.data
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.device.VirtualScreenPreviewState
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.stateful.speech.DictationState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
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

data class BotChatDetails(val workingFolder: String, val instructions: String?)

data class ChatTopBarState(
    val title: String = "Chat",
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
    val isGeneralChat: Boolean = true,
    val isStarting: Boolean = true,
    val isResponding: Boolean = false,
    val timeline: ChatTimelineState = ChatTimelineState(),
    val pageRevision: Long = 0,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
    val completedAssistantMessage: CompletedAssistantMessage? = null,
    val botDetails: BotChatDetails? = null,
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
    ) : ChatUiState
}

private sealed interface OpenPhase {
    data object Opening : OpenPhase
    data object Ready : OpenPhase
    data class Failed(val error: String) : OpenPhase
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

private fun buildChatUiState(cwd: String, phase: OpenPhase, sources: ChatSources): ChatUiState {
    if (phase is OpenPhase.Failed) return ChatUiState.Failed(cwd, phase.error)
    val opening = phase is OpenPhase.Opening
    val projects = sources.projects
    val dictation = sources.dictation
    val virtualScreenPreview = sources.virtualScreenPreview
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
        (chat is ChatState.NotStarted || chat is ChatState.Starting || chat is ChatState.Ready) && !dictationInProgress
    val canSteer = routeReady && isOpen && !pendingControl && isResponding && data.agentBusy && !dictationInProgress
    val canStop = routeReady && isOpen && !pendingControl && isResponding
    val canClear = routeReady && isOpen && !pendingControl && (chat is ChatState.NotStarted || chat is ChatState.Ready) &&
        !data.agentBusy && !data.loadingHistory && session.scheduled == 0 && !dictationInProgress
    val canAttach = !opening && session != null && !pendingControl &&
        (chat is ChatState.NotStarted || chat is ChatState.Starting || chat is ChatState.Ready)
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
        ),
        history = ChatHistoryState(
            cwd = cwd,
            isGeneralChat = cwd == OPEN_CHAT_CWD,
            isStarting = isStarting,
            isResponding = isResponding,
            timeline = timeline,
            pageRevision = data.historyPageRevision,
            hasOlderMessages = data.hasOlderMessages,
            loadingHistory = data.loadingHistory,
            historyError = data.historyError,
            completedAssistantMessage = data.completedAssistantMessage,
            botDetails = botDetails,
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
            dictationEnabled = canDictate && (visibleDictation as? DictationState.Idle)?.transcript == null,
            chatError = data.error,
        ),
        virtualScreenPreview = virtualScreenPreview,
    )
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
            OpenPhase.Opening,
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
                publishOpenPhase(OpenPhase.Failed(error))
                return
            }
            currentCoroutineContext().ensureActive()
            publishOpenPhase(OpenPhase.Ready)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            publishOpenPhase(OpenPhase.Failed(error.message ?: "Could not open the project."))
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
