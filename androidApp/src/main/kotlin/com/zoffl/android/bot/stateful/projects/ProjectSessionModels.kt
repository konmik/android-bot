package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ConversationSubmission
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.Result

enum class SessionAvailability { Open, Suspended, Deleting, Retired }

enum class SessionWorkerPhase { Unloaded, Starting, Active, Closing, Closed }

enum class SessionControlKind { Stop, Clear }

data class QueuedSessionPrompt(val id: String, val prompt: ChatPrompt)

data class SessionControlResult(val id: Long, val result: Result<Unit, String>)

data class ProjectSessionDetails(
    val chat: ChatState,
    val workerPhase: SessionWorkerPhase = SessionWorkerPhase.Unloaded,
    val workerClosure: Result<Unit, String> = Result.Success(Unit),
    val queuedPrompt: QueuedSessionPrompt? = null,
    val submission: ConversationSubmission? = null,
    val steering: ChatPrompt? = null,
    val pendingControlId: Long? = null,
    val pendingControlKind: SessionControlKind? = null,
    val lastControl: SessionControlResult? = null,
    val scheduledCount: Int = 0,
    val activeScheduledId: Long? = null,
    val historyRequests: Int = 0,
    val unloading: Boolean = false,
    val activeViewer: Boolean = false,
    val backupHeld: Boolean = false,
    val availability: SessionAvailability = SessionAvailability.Open,
    val requiresDeviceAccess: Boolean = false,
    val botInstructions: String? = null,
    val instructionsRevision: Long = -1L,
    val loadedInstructionsRevision: Long = -1L,
    val idleRevision: Long = 0L,
    val scheduledIdleRevision: Long = -1L,
    val backupToken: String? = null,
    val closingToken: String? = null,
    val lastDroppedPrompt: ChatPrompt? = null,
)

data class ProjectSessionState(
    val id: String,
    val cwd: String,
    val chat: ChatState,
    val activity: ChatPhase? = null,
    val scheduled: Int = 0,
    val pending: Boolean = false,
    val loaded: Boolean = false,
    val closing: Boolean = false,
    val unloading: Boolean = false,
    val activeViewer: Boolean = false,
    val availability: SessionAvailability = SessionAvailability.Open,
    val hasConfirmedEmptyHistory: Boolean = false,
    val botInstructions: String? = null,
    val botInstructionsLoaded: Boolean = true,
    val details: ProjectSessionDetails = ProjectSessionDetails(chat),
)

fun isWorkerLoaded(phase: SessionWorkerPhase) = phase != SessionWorkerPhase.Unloaded
fun isWorkerTerminal(phase: SessionWorkerPhase) = phase == SessionWorkerPhase.Closing || phase == SessionWorkerPhase.Closed
fun isWorkerRunning(phase: SessionWorkerPhase) = isWorkerLoaded(phase) && !isWorkerTerminal(phase)

fun projectFolderFromCwd(cwd: String): String? {
    if (!cwd.startsWith("/projects/")) return null
    val name = cwd.removePrefix("/projects/")
    return if (name.isNotEmpty() && '/' !in name) name else null
}

fun isBlankPrompt(prompt: ChatPrompt): Boolean =
    prompt.text.isBlank() && prompt.images.isEmpty()

private fun isChatReadyForSubmission(chat: ChatState): Boolean =
    chat is ChatState.Ready && !isChatDataBusy(chat.data)

private fun isWorkerAvailableForSubmission(d: ProjectSessionDetails): Boolean =
    d.workerPhase == SessionWorkerPhase.Active && d.pendingControlKind == null

fun canSubmitNow(d: ProjectSessionDetails): Boolean {
    if (!isWorkerAvailableForSubmission(d)) return false
    return isChatReadyForSubmission(d.chat)
}

private fun hasActiveRequests(d: ProjectSessionDetails): Boolean =
    d.scheduledCount > 0 || d.historyRequests > 0

private fun hasQueuedWork(d: ProjectSessionDetails): Boolean =
    d.pendingControlId != null || d.queuedPrompt != null

private fun hasPendingSessionWork(d: ProjectSessionDetails): Boolean =
    hasActiveRequests(d) || hasQueuedWork(d)

private fun hasBlockingBackupState(d: ProjectSessionDetails): Boolean =
    d.backupHeld || d.unloading || hasPendingSessionWork(d)

private fun hasNoPendingMessages(d: ProjectSessionDetails): Boolean =
    d.submission == null && d.steering == null

private fun isActiveIdleForBackup(d: ProjectSessionDetails): Boolean =
    canSubmitNow(d) && d.chat.data.activity == PiActivity.Idle && hasNoPendingMessages(d)

private fun permitsBackupForPhase(d: ProjectSessionDetails): Boolean {
    if (d.workerPhase == SessionWorkerPhase.Unloaded) return true
    if (d.workerPhase == SessionWorkerPhase.Closed) return d.workerClosure is Result.Success
    if (d.workerPhase == SessionWorkerPhase.Active) return isActiveIdleForBackup(d)
    return false
}

fun permitsBackup(d: ProjectSessionDetails): Boolean =
    !hasBlockingBackupState(d) && permitsBackupForPhase(d)

private fun isLoadedAndOpen(s: ProjectSessionState): Boolean =
    s.availability == SessionAvailability.Open && s.loaded && !s.closing

private fun hasNoIdleBlockers(s: ProjectSessionState): Boolean =
    !s.unloading && !s.activeViewer && s.scheduled == 0 && !s.pending

private fun isIdleActivity(activity: ChatPhase?): Boolean =
    activity != ChatPhase.Starting && activity != ChatPhase.Responding && activity != ChatPhase.Finishing

fun canUnloadWhenIdle(s: ProjectSessionState): Boolean =
    isLoadedAndOpen(s) && hasNoIdleBlockers(s) && isIdleActivity(s.activity)

fun projectSessionState(location: SessionLocation, local: ProjectSessionDetails): ProjectSessionState {
    val chat = deriveProjectChat(location, local)
    val closing = local.workerPhase == SessionWorkerPhase.Closing
    val emptyHistory = hasConfirmedEmptyHistory(local.workerPhase, chat)
    return ProjectSessionState(
        id = location.id,
        cwd = location.cwd,
        chat = chat,
        activity = deriveSessionActivity(local, chat, closing),
        scheduled = local.scheduledCount,
        pending = hasPendingOverlay(local),
        loaded = isWorkerLoaded(local.workerPhase),
        closing = closing,
        unloading = local.unloading,
        activeViewer = local.activeViewer,
        availability = local.availability,
        hasConfirmedEmptyHistory = emptyHistory,
        botInstructions = if (emptyHistory) local.botInstructions else null,
        botInstructionsLoaded = areBotInstructionsLoaded(location.cwd, local, chat),
        details = local,
    )
}

private fun areBotInstructionsLoaded(cwd: String, local: ProjectSessionDetails, chat: ChatState): Boolean =
    projectFolderFromCwd(cwd) == null || local.loadedInstructionsRevision == chat.data.historyPageRevision

private fun deriveProjectChat(location: SessionLocation, local: ProjectSessionDetails): ChatState {
    val requiresAccess = !isWorkerTerminal(local.workerPhase) && local.requiresDeviceAccess
    val base = local.chat.withData(local.chat.data.copy(cwd = location.cwd, requiresDeviceControlAccess = requiresAccess))
    val withQueued = appendQueuedPrompt(base, local.queuedPrompt)
    return applyHistoryLoading(withQueued, local.historyRequests)
}

private fun appendQueuedPrompt(chat: ChatState, queued: QueuedSessionPrompt?): ChatState {
    if (queued == null) return chat
    val message = queuedChatMessage(queued)
    return chat.withData(chat.data.copy(messages = chat.data.messages + message))
}

private fun queuedChatMessage(queued: QueuedSessionPrompt): ChatMessage {
    val content = mutableListOf<ChatContent>()
    if (queued.prompt.text.isNotEmpty()) content.add(ChatContent.Text(queued.prompt.text))
    for (image in queued.prompt.images) content.add(ChatContent.Image(image))
    return ChatMessage(ChatRole.User, content, id = queued.id)
}

private fun applyHistoryLoading(chat: ChatState, historyRequests: Int): ChatState =
    if (historyRequests > 0) chat.withData(chat.data.copy(loadingHistory = true)) else chat

private fun hasPendingOverlay(local: ProjectSessionDetails): Boolean =
    local.queuedPrompt != null || local.historyRequests > 0

private fun isFinishingActivity(closing: Boolean, phase: ChatPhase): Boolean =
    closing || phase == ChatPhase.Finishing

private fun isStartingActivity(local: ProjectSessionDetails, phase: ChatPhase): Boolean =
    local.queuedPrompt != null || phase == ChatPhase.Starting

private fun isChatDataBusy(data: ChatConversationData): Boolean =
    data.agentBusy || data.loadingHistory

private fun hasSessionRespondingWork(local: ProjectSessionDetails): Boolean =
    local.scheduledCount > 0 || local.pendingControlKind != null

private fun isRespondingActivity(local: ProjectSessionDetails, chat: ChatState, phase: ChatPhase): Boolean =
    isChatDataBusy(chat.data) || hasSessionRespondingWork(local) || phase == ChatPhase.Responding

private fun nonFinishingActivity(local: ProjectSessionDetails, chat: ChatState, phase: ChatPhase): ChatPhase? = when {
    isStartingActivity(local, phase) -> ChatPhase.Starting
    isRespondingActivity(local, chat, phase) -> ChatPhase.Responding
    isWorkerLoaded(local.workerPhase) -> phase
    else -> null
}

private fun deriveSessionActivity(local: ProjectSessionDetails, chat: ChatState, closing: Boolean): ChatPhase? {
    val phase = chatPhaseOf(chat)
    return if (isFinishingActivity(closing, phase)) ChatPhase.Finishing else nonFinishingActivity(local, chat, phase)
}

private fun isHistoryConfirmedEmpty(data: ChatConversationData): Boolean =
    data.messages.isEmpty() && !data.hasOlderMessages && !data.loadingHistory

private fun hasConfirmedEmptyHistory(workerPhase: SessionWorkerPhase, chat: ChatState): Boolean =
    workerPhase == SessionWorkerPhase.Active && chat is ChatState.Ready && isHistoryConfirmedEmpty(chat.data)

fun assistantOutputAfter(messages: List<ChatMessage>, priorCount: Int): String? {
    val texts = mutableListOf<String>()
    for (index in priorCount until messages.size) {
        val message = messages[index]
        if (message.role == ChatRole.Assistant) texts.add(chatMessageText(message))
    }
    val joined = texts.joinToString("\n\n")
    return if (joined.isBlank()) null else joined
}
