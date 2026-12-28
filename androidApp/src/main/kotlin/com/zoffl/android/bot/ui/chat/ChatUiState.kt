package com.zoffl.android.bot.ui.chat

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.ThinkingLevel
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.device.VirtualScreenPreviewState
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.stateful.speech.microphoneGranted
import com.zoffl.android.bot.stateful.speech.owner
import com.zoffl.android.bot.util.UiText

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
    val hasHistoryToClear: Boolean = false,
    val hasAssistantMessages: Boolean = false,
    val scheduledRuns: Int = 0,
    val virtualScreenPreview: VirtualScreenPreviewState = VirtualScreenPreviewState.Hidden,
)

data class ChatHistoryState(
    val isStarting: Boolean = true,
    val isResponding: Boolean = false,
    val content: ChatContentState = ChatContentState.Loading,
    val pageRevision: Long = 0,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val showHistoryLoading: Boolean = false,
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

data class RejectedChatPrompt(val id: String, val prompt: ChatPrompt)

sealed interface ChatUiState {
    data class Failed(val error: UiText) : ChatUiState
    data class Conversation(
        val cwd: String,
        val topBar: ChatTopBarState,
        val history: ChatHistoryState,
        val composer: ChatComposerState,
        val rejectedPrompt: RejectedChatPrompt? = null,
    ) : ChatUiState
}

sealed interface ChatOpenPhase {
    data object Opening : ChatOpenPhase
    data object Ready : ChatOpenPhase
    data class Failed(val error: UiText) : ChatOpenPhase
}

data class ChatSources(
    val projects: ProjectChatsState,
    val dictation: DictationState,
    val virtualScreenPreview: VirtualScreenPreviewState,
)

private data class ChatActionAvailability(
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

fun isActiveSessionLoaded(cwd: String, projectFolder: String?, projects: ProjectChatsState): Boolean {
    if (projects.projects.selectedFolder != projectFolder) return false
    return isOpenLoadedSession(projects.sessions[cwd], projects.chat.data.cwd, cwd)
}

private fun isOpenLoadedSession(session: ProjectSessionState?, activeCwd: String?, cwd: String): Boolean =
    session != null && session.loaded && session.availability == SessionAvailability.Open && activeCwd == cwd

fun isChatDictationRouteEligible(cwd: String, projects: ProjectChatsState): Boolean {
    val session = projects.sessions[cwd]
    val chat = session?.chat ?: ChatState.Starting()
    val routeReady = isRouteReady(opening = false, session = session, activeCwd = projects.chat.data.cwd, cwd = cwd)
    return canDictateInChat(routeReady, chat)
}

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

private fun visibleDictationState(dictation: DictationState, canDictate: Boolean, ownerId: String): DictationState {
    if (isOwnedByOther(dictation.owner, ownerId)) {
        return DictationState.Idle(microphoneGranted = dictation.microphoneGranted)
    }
    return if (canDictate) dictation else stripHiddenTranscript(dictation)
}

private fun isOwnedByOther(owner: String?, ownerId: String): Boolean =
    owner != null && owner != ownerId

private fun stripHiddenTranscript(dictation: DictationState): DictationState =
    if (dictation is DictationState.Idle && dictation.transcript != null) dictation.copy(transcript = null) else dictation

private fun hasDictationTranscript(dictation: DictationState): Boolean =
    dictation is DictationState.Idle && dictation.transcript != null

private fun isDictationInProgress(dictation: DictationState): Boolean =
    dictation !is DictationState.Idle || dictation.transcript != null || dictation.starting

private fun isDictationEnabled(canDictate: Boolean, visibleDictation: DictationState): Boolean =
    canDictate && !hasDictationTranscript(visibleDictation) && (visibleDictation as? DictationState.Idle)?.starting != true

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
    if (timeline.turns.isNotEmpty()) return ChatContentState.Messages(timeline)
    if (isFailed) return ChatContentState.Failed
    return emptyOrLoadingChatContent(cwd, project, session)
}

private fun emptyOrLoadingChatContent(
    cwd: String,
    project: Project?,
    session: ProjectSessionState?,
): ChatContentState {
    if (session == null || !session.hasConfirmedEmptyHistory) return ChatContentState.Loading
    if (cwd == OPEN_CHAT_CWD) return ChatContentState.Empty.General
    return if (project == null || !session.botInstructionsLoaded) ChatContentState.Loading
    else ChatContentState.Empty.Bot(projectCwd(project), session.botInstructions)
}

private fun projectTitle(project: Project?): UiText =
    project?.name?.let(UiText::Literal) ?: UiText.Resource(R.string.chat_title_default)

private fun scheduledCount(session: ProjectSessionState?): Int = session?.scheduled ?: 0

private fun isDictationHeldByOther(dictation: DictationState, ownerId: String): Boolean {
    if (!isOwnedByOther(dictation.owner, ownerId)) return false
    return isDictationInProgress(dictation)
}

private fun chatAvailability(
    opening: Boolean,
    session: ProjectSessionState?,
    activeCwd: String?,
    cwd: String,
    chat: ChatState,
    dictation: DictationState,
    ownerId: String,
): ChatActionAvailability {
    val routeReady = isRouteReady(opening, session, activeCwd, cwd)
    val pendingControl = hasPendingControl(chat)
    val controlReady = isControlReady(routeReady, session, pendingControl)
    val canDictate = canDictateInChat(routeReady, chat) && !isDictationHeldByOther(dictation, ownerId)
    val visibleDictation = visibleDictationState(dictation, canDictate, ownerId)
    val dictationInProgress = isDictationInProgress(visibleDictation)
    return ChatActionAvailability(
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
    hasHistoryToClear = data.messages.isNotEmpty() || data.hasOlderMessages,
    hasAssistantMessages = data.messages.any { it.role == ChatRole.Assistant },
    scheduledRuns = scheduledCount(session),
    virtualScreenPreview = virtualScreenPreview,
)

private fun buildHistoryState(
    cwd: String,
    opening: Boolean,
    project: Project?,
    session: ProjectSessionState?,
    data: ChatConversationData,
    availability: ChatActionAvailability,
): ChatHistoryState = ChatHistoryState(
    isStarting = availability.isStarting,
    isResponding = availability.isResponding,
    content = chatContentFor(cwd, project, session, data, availability.isFailed),
    pageRevision = data.historyPageRevision,
    hasOlderMessages = data.hasOlderMessages,
    loadingHistory = data.loadingHistory,
    showHistoryLoading = !opening && data.loadingHistory,
    historyError = data.historyError,
    completedAssistantMessage = data.completedAssistantMessage,
)

private fun buildComposerState(
    opening: Boolean,
    data: ChatConversationData,
    availability: ChatActionAvailability,
): ChatComposerState = ChatComposerState(
    statusMessage = activeActivityMessage(data),
    inputEnabled = !opening && !availability.isFailed,
    sendEnabled = availability.canSend,
    showSteer = availability.isResponding,
    steerEnabled = availability.canSteer,
    attachEnabled = availability.canAttach,
    dictation = availability.visibleDictation,
    dictationEnabled = isDictationEnabled(availability.canDictate, availability.visibleDictation),
    chatError = data.error,
)

private fun activeActivityMessage(data: ChatConversationData): String? =
    data.activityMessage?.takeIf { data.activity != PiActivity.Idle && it.isNotEmpty() }

private fun buildConversationState(
    cwd: String,
    opening: Boolean,
    sources: ChatSources,
    rejectedPrompt: RejectedChatPrompt?,
    ownerId: String,
): ChatUiState.Conversation {
    val projects = sources.projects
    val session = projects.sessions[cwd]
    val project = findProject(projects, cwd)
    val chat = session?.chat ?: ChatState.Starting()
    val data = chat.data
    val availability = chatAvailability(opening, session, projects.chat.data.cwd, cwd, chat, sources.dictation, ownerId)
    return ChatUiState.Conversation(
        cwd = cwd,
        topBar = buildTopBarState(project, data, availability, session, sources.virtualScreenPreview),
        history = buildHistoryState(cwd, opening, project, session, data, availability),
        composer = buildComposerState(opening, data, availability),
        rejectedPrompt = rejectedPrompt,
    )
}

fun buildChatUiState(
    cwd: String,
    phase: ChatOpenPhase,
    sources: ChatSources,
    ownerId: String,
    rejectedPrompt: RejectedChatPrompt? = null,
): ChatUiState {
    if (phase is ChatOpenPhase.Failed) return ChatUiState.Failed(phase.error)
    return buildConversationState(cwd, phase is ChatOpenPhase.Opening, sources, rejectedPrompt, ownerId)
}
