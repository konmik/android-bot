package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.annotation.MainThread
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.coerceIn
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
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
import java.io.File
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatDraftPrompt(val text: String = "", val selection: TextRange = TextRange.Zero)

data class ChatDraftState(val prompt: ChatDraftPrompt = ChatDraftPrompt(), val attachments: List<ChatImage> = emptyList())

data class CameraCaptureTarget(val path: String, val uri: Uri)

data class ChatUiState(
    val topBar: ChatTopBarState = ChatTopBarState(),
    val history: ChatHistoryState = ChatHistoryState(),
    val composer: ChatComposerState = ChatComposerState(),
    val context: ChatContextState,
    val commands: ChatCommandsState = ChatCommandsState(),
)

data class ChatTopBarState(
    val title: String = "Chat",
    val activity: PiActivity = PiActivity.Idle,
    val activityMessage: String? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.Off,
    val control: ChatControl = ChatControl.Clear,
)

data class ChatHistoryState(
    val cwd: String? = null,
    val phase: ChatPhase = ChatPhase.Starting,
    val messages: List<ChatMessage> = emptyList(),
    val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false,
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
    val showLoading: Boolean = true,
    val canHoldComposerClearance: Boolean = true,
)

data class ChatComposerState(
    val draft: ChatDraftState = ChatDraftState(),
    val attachmentMenu: ChatAttachmentMenuState = ChatAttachmentMenuState(),
    val error: String? = null,
    val rejectedPrompt: ChatPrompt? = null,
    val editorEnabled: Boolean = true,
    val action: ChatPromptAction = ChatPromptAction.Send,
)

enum class ChatPromptAction { Send, Steer }

data class ChatAttachmentMenuState(
    val imageImport: ChatAttachmentImport = ChatAttachmentImport.Inactive,
    val error: String? = null,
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
)

enum class ChatRouteAccess { Unavailable, Opening, ControlsOnly, Ready }

data class ChatCommandsState(
    val queuedOperations: List<QueuedChatOperation> = emptyList(),
    val stopRequestsInFlight: Int = 0,
    val error: String? = null,
    val lastChatClearId: String? = null,
    val isSessionOpen: Boolean = false,
    val hasPendingPrompt: Boolean = false,
    val scheduledRunCount: Int = 0,
    val agentBusy: Boolean = false,
    val pendingControl: ChatControl? = null,
)

enum class ChatOperation { Send, Steer, Clear }

class QueuedChatOperation(val operation: ChatOperation)

private fun ChatUiState.hasOperation(operation: ChatOperation): Boolean =
    commands.queuedOperations.any { it.operation == operation }

private fun ChatUiState.canUseReadyRoute(): Boolean = context.routeAccess == ChatRouteAccess.Ready

private fun ChatUiState.hasActiveImport(): Boolean = composer.attachmentMenu.imageImport is ChatAttachmentImport.Importing

private fun ChatUiState.canEnqueueDraftPrompt(): Boolean = canUseReadyRoute() && commands.isSessionOpen &&
    commands.pendingControl == null && !hasActiveImport() &&
    (composer.draft.prompt.text.isNotBlank() || composer.draft.attachments.isNotEmpty())

private fun ChatUiState.canSubmitPrompt(): Boolean = canEnqueueDraftPrompt() &&
    commands.scheduledRunCount == 0 && !commands.hasPendingPrompt &&
    history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready)

private fun ChatUiState.canSteerPrompt(): Boolean = canEnqueueDraftPrompt() &&
    history.phase == ChatPhase.Responding && commands.agentBusy

fun ChatUiState.canDictateChatPrompt(): Boolean =
    canUseReadyRoute() && !hasOperation(ChatOperation.Clear) &&
        history.phase != ChatPhase.Failed && commands.pendingControl != ChatControl.Clear

private fun ChatUiState.canControl(): Boolean =
    context.routeAccess in setOf(ChatRouteAccess.Ready, ChatRouteAccess.ControlsOnly) &&
        commands.isSessionOpen && commands.pendingControl == null

private fun ChatUiState.canStopConversation(): Boolean = canControl() && history.phase == ChatPhase.Responding

private fun ChatUiState.canClearConversation(): Boolean = canControl() &&
    history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) &&
    !commands.agentBusy && !history.loadingHistory && commands.scheduledRunCount == 0 && !hasActiveImport()

fun ChatUiState.isChatControlEnabled(): Boolean = when (topBar.control) {
    ChatControl.Stop -> commands.stopRequestsInFlight == 0 && canStopConversation()
    ChatControl.Clear -> !hasOperation(ChatOperation.Clear) && canClearConversation()
}

fun ChatUiState.isChatPromptActionEnabled(): Boolean = when (composer.action) {
    ChatPromptAction.Send -> !hasOperation(ChatOperation.Send) && canSubmitPrompt()
    ChatPromptAction.Steer -> !hasOperation(ChatOperation.Steer) && canSteerPrompt()
}

fun ChatUiState.canAddChatAttachment(): Boolean =
    context.error == null && context.routeAccess != ChatRouteAccess.Opening && history.cwd != null &&
        history.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) &&
        commands.queuedOperations.isEmpty() && commands.stopRequestsInFlight == 0 &&
        commands.pendingControl == null && !hasActiveImport()

fun chatBannerMessage(context: ChatContextState, commands: ChatCommandsState): String? =
    context.openingError ?: commands.error ?: commands.scheduledRunCount.takeIf { it > 0 }
        ?.let { "$it scheduled task${if (it == 1) "" else "s"}" }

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
)

private fun ChatUiState.withObservation(observation: ChatObservation): ChatUiState {
    val (session, projects, route, setupReady) = observation
    val conversation = session.chat
    val responding = conversation.phase == ChatPhase.Responding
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
            control = if (responding) ChatControl.Stop else ChatControl.Clear,
        ),
        history = ChatHistoryState(
            cwd = conversation.cwd,
            phase = conversation.phase,
            messages = conversation.messages,
            historyCursor = conversation.historyCursor,
            hasOlderMessages = conversation.hasOlderMessages,
            loadingHistory = conversation.loadingHistory,
            historyError = conversation.historyError,
            showLoading = conversation.phase == ChatPhase.Starting && conversation.messages.isEmpty() || conversation.loadingHistory,
            canHoldComposerClearance = conversation.rejectedPrompt == null && conversation.error == null &&
                conversation.phase != ChatPhase.Failed,
        ),
        composer = composer.copy(
            error = conversation.error,
            rejectedPrompt = conversation.rejectedPrompt,
            editorEnabled = !route.isOpeningProject && conversation.phase != ChatPhase.Failed,
            action = if (responding) ChatPromptAction.Steer else ChatPromptAction.Send,
        ),
        context = context.copy(routeAccess = routeAccess, error = null, openingError = route.error),
        commands = commands.copy(
            isSessionOpen = session.availability == SessionAvailability.Open,
            hasPendingPrompt = session.pending,
            scheduledRunCount = session.scheduled,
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
        editorEnabled = true,
        action = ChatPromptAction.Send,
    ),
    context = ChatContextState(context.cwd, context.routeId, error = error),
    commands = commands.copy(
        isSessionOpen = false,
        hasPendingPrompt = false,
        scheduledRunCount = 0,
        agentBusy = false,
        pendingControl = null,
    ),
)

class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val setupReadiness: SetupReadiness,
    private val chatRouteRegistry: ChatRouteRegistry,
    dictationSessions: DictationSessions,
    private val androidMicrophonePermission: AndroidMicrophonePermission,
    private val cameraCaptures: CameraCaptures,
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
            combine(session.state, projectChats.state, route.state, setupReadiness.state) { sessionState, projectsState, routeState, setup ->
                ChatObservation(sessionState, projectsState, routeState, setup is SetupReady)
            }.collect { observation ->
                mutableState.update { it.withObservation(observation) }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictationSession.transcripts.collect { transcript ->
                if (canDictateNow()) editPrompt(state.value.composer.draft.prompt.insertDictation(transcript.text))
            }
        }
        viewModelScope.launch {
            state.map(ChatUiState::canDictateChatPrompt).distinctUntilChanged().collect(dictationSession::setEnabled)
        }
        viewModelScope.launch {
            val session = projectChats.context(state.value.context.cwd).getOrElse { return@launch }
            session.state.map { it.chat.rejectedPrompt }.distinctUntilChanged().collect { rejected ->
                val current = mutableState.value.composer.draft
                if (rejected != null && current.prompt.text.isEmpty() && current.attachments.isEmpty()) {
                    val prompt = ChatDraftPrompt(rejected.text, TextRange(rejected.text.length))
                    saveDraft(ChatDraftState(prompt, rejected.images.toList()))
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
                    prompt = ChatDraftPrompt(savedStateHandle["prompt"] ?: "",
                        TextRange(savedStateHandle["selectionStart"] ?: 0, savedStateHandle["selectionEnd"] ?: 0)).withClampedSelection(),
                    attachments = savedStateHandle.get<ArrayList<String>>("attachments").orEmpty()
                        .chunked(2).map { ChatImage(it[0], it[1]) },
                ),
            ),
        )
        return chatContext(cwd, routeId).map { (session, route) ->
            initial.withObservation(ChatObservation(session.state.value, projectChats.state.value, route.state.value, setupReady))
        }.getOrElse { initial.withContextError(it) }
    }

    private fun chatContext(cwd: String, routeId: String): Result<Pair<ProjectSession, DefaultChatRoute>, String> =
        projectChats.context(cwd).flatMap { session -> chatRouteRegistry[routeId].map { session to it } }

    private fun updateAttachmentMenu(change: (ChatAttachmentMenuState) -> ChatAttachmentMenuState) {
        mutableState.update { current ->
            current.copy(composer = current.composer.copy(attachmentMenu = change(current.composer.attachmentMenu)))
        }
    }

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

    fun onImagePicked(uri: Uri) = importImageAttachment(uri)

    fun onCameraResult(path: String, photoTaken: Boolean) {
        val file = File(path)
        if (photoTaken) importImageAttachment(Uri.fromFile(file), file)
        else file.delete()
    }

    @MainThread
    fun prepareCameraCapture(): CameraCaptureTarget? {
        val (file, uri) = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        return CameraCaptureTarget(file.absolutePath, uri)
    }

    fun onImagePickerLaunchFailed(message: String?) = showAttachmentError(message ?: "Could not open the image picker.")

    fun onCameraLaunchFailed(path: String, message: String?) {
        File(path).delete()
        showAttachmentError(message ?: "Could not open the camera.")
    }

    fun onChatContentShown() {
        updateAttachmentMenu {
            if (it.imageImport == ChatAttachmentImport.Inactive) it.copy(imageImport = ChatAttachmentImport.Idle) else it
        }
    }

    fun onChatContentDisposed(discardDraft: Boolean = false, recreatingActivity: Boolean = false) {
        if (recreatingActivity && !discardDraft) return
        updateAttachmentMenu { ChatAttachmentMenuState() }
        if (discardDraft) saveDraft(ChatDraftState())
        dictationSession.cancel()
    }

    private fun showAttachmentError(message: String) {
        updateAttachmentMenu { it.copy(error = message) }
    }

    private fun importImageAttachment(uri: Uri, temporaryCameraFile: File? = null) {
        val current = state.value
        if (current.composer.attachmentMenu.imageImport == ChatAttachmentImport.Inactive) {
            temporaryCameraFile?.delete()
            return
        }
        val importing = ChatAttachmentImport.Importing(UUID.randomUUID().toString())
        updateAttachmentMenu { it.copy(imageImport = importing, error = null) }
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
                temporaryCameraFile?.delete()
                updateAttachmentMenu {
                    if (it.imageImport == importing) it.copy(imageImport = ChatAttachmentImport.Idle) else it
                }
            }
        }
    }

    fun editPrompt(prompt: ChatDraftPrompt) =
        saveDraft(mutableState.value.composer.draft.copy(prompt = prompt.withClampedSelection()))

    fun removeAttachment(image: ChatImage) {
        val current = mutableState.value.composer.draft
        saveDraft(current.copy(attachments = current.attachments.filterNot { it.path == image.path }))
    }

    private fun addAttachment(image: ChatImage) {
        val current = mutableState.value.composer.draft
        saveDraft(current.copy(attachments = current.attachments + image))
    }

    private fun saveDraft(next: ChatDraftState) {
        if (mutableState.value.composer.draft == next) return
        savedStateHandle["prompt"] = next.prompt.text
        savedStateHandle["selectionStart"] = next.prompt.selection.start
        savedStateHandle["selectionEnd"] = next.prompt.selection.end
        savedStateHandle["attachments"] = ArrayList(next.attachments.flatMap { listOf(it.path, it.mimeType) })
        mutableState.update { it.copy(composer = it.composer.copy(draft = next)) }
    }

    private fun clearDraftIfCurrent(snapshot: ChatDraftState) {
        if (mutableState.value.composer.draft === snapshot) saveDraft(ChatDraftState())
    }

    private fun canDictateNow(): Boolean = commandContext().map { it.second.canDictateChatPrompt() }.getOrElse { false }

    private fun isDictating(): Boolean = dictationSession.state.value.recognitionInProgress

    suspend fun observeDictation(onChanged: (DictationState) -> Unit) {
        dictationSession.state.collect { onChanged(it) }
    }

    fun toggleDictation() {
        val enabled = canDictateNow()
        dictationSession.setEnabled(enabled)
        if (!enabled) return
        dictationSession.toggle(androidMicrophonePermission.granted())
    }

    fun setDictationResumed(resumed: Boolean) {
        dictationSession.setEnabled(canDictateNow())
        dictationSession.setResumed(resumed)
    }

    fun canSubmitNow(): Boolean = !isDictating() && commandContext().map { (_, current) ->
        current.composer.action == ChatPromptAction.Send && current.isChatPromptActionEnabled()
    }.getOrElse { false }

    suspend fun submit(): Boolean {
        val submitted = mutableState.value.composer.draft
        return runQueuedOperation(ChatOperation.Send) {
            val (target, current) = commandContext().getOrElse { return@runQueuedOperation false }
            if (current.composer.draft !== submitted || !current.canSubmitPrompt() || isDictating()) return@runQueuedOperation false
            mutableState.update { it.copy(commands = it.commands.copy(error = null)) }
            enqueueDraftPrompt(target, submitted, ProjectSession::send)
        }
    }

    suspend fun steer(): Boolean {
        val submitted = mutableState.value.composer.draft
        return runQueuedOperation(ChatOperation.Steer) {
            val (target, current) = commandContext().getOrElse { return@runQueuedOperation false }
            if (current.composer.draft !== submitted || !current.canSteerPrompt() || isDictating()) return@runQueuedOperation false
            mutableState.update { it.copy(commands = it.commands.copy(error = null)) }
            enqueueDraftPrompt(target, submitted, ProjectSession::steer)
        }
    }

    private suspend fun <T> runQueuedOperation(operation: ChatOperation, run: suspend () -> T): T {
        val queued = QueuedChatOperation(operation)
        mutableState.update { it.copy(commands = it.commands.copy(queuedOperations = it.commands.queuedOperations + queued)) }
        try {
            state.first { it.commands.queuedOperations.firstOrNull() === queued }
            return run()
        } finally {
            mutableState.update { it.copy(commands = it.commands.copy(queuedOperations = it.commands.queuedOperations - queued)) }
        }
    }

    private suspend fun enqueueDraftPrompt(
        target: ProjectSession,
        submitted: ChatDraftState,
        enqueue: suspend (ProjectSession, ChatPrompt) -> Result<Unit, String>,
    ): Boolean {
        val prompt = ChatPrompt(submitted.prompt.text, submitted.attachments)
        val previousRejection = target.state.value.chat.rejectedPrompt
        if (!recordResult(enqueue(target, prompt))) return false
        val rejection = target.state.value.chat.rejectedPrompt
        if (rejection === previousRejection || rejection != prompt) clearDraftIfCurrent(submitted)
        return true
    }

    private fun recordResult(result: Result<Unit, String>): Boolean = when (result) {
        is Result.Success -> true
        is Result.Failure -> {
            mutableState.update { it.copy(commands = it.commands.copy(error = result.error)) }
            false
        }
    }

    fun stop() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val (target, current) = commandContext().getOrElse { return@launch }
            if (!current.canStopConversation()) return@launch
            mutableState.update {
                it.copy(commands = it.commands.copy(stopRequestsInFlight = it.commands.stopRequestsInFlight + 1, error = null))
            }
            try {
                recordResult(target.control(ChatControl.Stop))
            } finally {
                mutableState.update {
                    it.copy(commands = it.commands.copy(stopRequestsInFlight = it.commands.stopRequestsInFlight - 1))
                }
            }
        }
    }

    fun clearChat() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (isDictating()) return@launch
            val original = mutableState.value.composer.draft
            runQueuedOperation(ChatOperation.Clear) {
                val (target, current) = commandContext().getOrElse { return@runQueuedOperation }
                if (!current.canClearConversation() || isDictating()) return@runQueuedOperation
                mutableState.update { it.copy(commands = it.commands.copy(error = null)) }
                if (!recordResult(target.control(ChatControl.Clear))) return@runQueuedOperation
                val clearId = UUID.randomUUID().toString()
                mutableState.update {
                    val menu = it.composer.attachmentMenu
                    val imageImport = if (menu.imageImport is ChatAttachmentImport.Importing) ChatAttachmentImport.Idle else menu.imageImport
                    it.copy(
                        commands = it.commands.copy(lastChatClearId = clearId),
                        composer = it.composer.copy(attachmentMenu = menu.copy(imageImport = imageImport, error = null)),
                    )
                }
                dictationSession.cancel()
                clearDraftIfCurrent(original)
            }
        }
    }

    override fun onCleared() {
        dictationSession.cancel()
        updateAttachmentMenu { it.copy(imageImport = ChatAttachmentImport.Inactive) }
    }
}

private fun ChatDraftPrompt.withClampedSelection() = copy(selection = selection.coerceIn(0, text.length))

fun ChatDraftPrompt.insertDictation(transcript: String): ChatDraftPrompt {
    val before = text.substring(0, selection.min)
    val after = text.substring(selection.max)
    fun needsSpace(left: Char?, right: Char?): Boolean = left != null && right != null &&
        !left.isWhitespace() && !right.isWhitespace() && left !in "([{" && right !in ".,!?;:)]}"
    val leading = if (needsSpace(before.lastOrNull(), transcript.firstOrNull())) " " else ""
    val trailing = if (needsSpace(transcript.lastOrNull(), after.firstOrNull())) " " else ""
    return ChatDraftPrompt(
        text = before + leading + transcript + trailing + after,
        selection = TextRange(before.length + leading.length + transcript.length),
    )
}
