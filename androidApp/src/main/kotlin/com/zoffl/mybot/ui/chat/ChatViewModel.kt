package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.coerceIn
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatDraftPrompt(val text: String = "", val selection: TextRange = TextRange.Zero)

data class ChatDraftState(val prompt: ChatDraftPrompt = ChatDraftPrompt(), val attachments: List<ChatImage> = emptyList())

data class ChatComposerState(
    val prompt: ChatDraftPrompt = ChatDraftPrompt(),
    val attachments: List<ChatImage> = emptyList(),
    val importingImage: Boolean = false,
    val attachmentError: String? = null,
    val dictation: DictationState = DictationState(),
)

data class ChatUiState(
    val draft: ChatDraftState,
    val dependencies: ChatScreenDependencies,
    val queuedOperations: List<QueuedChatOperation> = emptyList(),
    val stopping: Int = 0,
    val operationError: String? = null,
    val lastClearId: String? = null,
) {
    val contextError: String? get() = dependencies.contextError
    val chat: ChatState get() = dependencies.chat
    val projectName: String? get() = dependencies.projectName
    val notice: String? get() = dependencies.route?.error ?: operationError
    val changingSession: Boolean get() = dependencies.route?.loading == true
    val scheduled: Int get() = dependencies.scheduled
    val composer: ChatComposerState get() = ChatComposerState(
        prompt = draft.prompt,
        attachments = draft.attachments,
        importingImage = dependencies.attachment.importingImage,
        attachmentError = dependencies.attachment.attachmentError,
        dictation = dependencies.dictation,
    )
    val canAttachImages: Boolean get() = contextError == null && queuedOperations.isEmpty() && stopping == 0 && chat.pendingControl == null
    val canDictate: Boolean get() = canUseReadyRoute() && !hasOperation(ChatOperation.Clear) &&
        chat.phase != ChatPhase.Failed && chat.pendingControl != ChatControl.Clear
    val canSubmit: Boolean get() = !hasOperation(ChatOperation.Send) && canSubmitPrompt()
    val canSteer: Boolean get() = !hasOperation(ChatOperation.Steer) && canSteerPrompt()
    val canStop: Boolean get() = stopping == 0 && canStopConversation()
    val canClear: Boolean get() = !hasOperation(ChatOperation.Clear) && canClearConversation()
}

data class ChatScreenDependencies(
    val chat: ChatState = ChatState(),
    val route: ChatRouteState? = null,
    val projectName: String? = null,
    val contextError: String? = null,
    val selected: Boolean = false,
    val setupReady: Boolean,
    val available: Boolean = false,
    val pending: Boolean = false,
    val scheduled: Int = 0,
    val attachment: ChatAttachmentState,
    val dictation: DictationState,
)

private data class ChatDependencies(val chat: ChatState, val sessions: ProjectChatsState, val route: ChatRouteState,
    val scheduled: Int, val pending: Boolean, val available: Boolean)

enum class ChatOperation { Send, Steer, Clear }

class QueuedChatOperation(val operation: ChatOperation)

private fun ChatUiState.hasOperation(operation: ChatOperation): Boolean = queuedOperations.any { it.operation == operation }

private fun ChatUiState.canUseRoute(): Boolean = dependencies.selected && dependencies.route?.loading == false

private fun ChatUiState.canUseReadyRoute(): Boolean = canUseRoute() && dependencies.setupReady && dependencies.route?.setupRequired == false

private fun ChatUiState.canSendPrompt(): Boolean = canUseReadyRoute() && dependencies.available && chat.pendingControl == null &&
    !dependencies.attachment.importingImage && !dependencies.dictation.busy &&
    (draft.prompt.text.isNotBlank() || draft.attachments.isNotEmpty())

private fun ChatUiState.canSubmitPrompt(): Boolean = canSendPrompt() && scheduled == 0 && !dependencies.pending &&
    chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready)

private fun ChatUiState.canSteerPrompt(): Boolean = canSendPrompt() && chat.phase == ChatPhase.Responding && chat.agentBusy

private fun ChatUiState.canControl(): Boolean = dependencies.available && canUseRoute() && chat.pendingControl == null

private fun ChatUiState.canStopConversation(): Boolean = canControl() && chat.phase == ChatPhase.Responding

private fun ChatUiState.canClearConversation(): Boolean = canControl() && chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) &&
    !chat.agentBusy && !chat.loadingHistory && scheduled == 0 && !dependencies.attachment.importingImage && !dependencies.dictation.busy

private fun chatDependencies(chat: ProjectSessionState, sessions: ProjectChatsState, route: ChatRouteState) =
    ChatDependencies(chat.chat, sessions, route, chat.scheduled, chat.pending, chat.availability == SessionAvailability.Open)

data class ChatRouteState(
    val cwd: String? = null,
    val loading: Boolean = true,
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

data class ChatComposerLaunch(val cwd: String, val routeId: String)

class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    projectChats: ProjectChats,
    private val setupReadiness: SetupReadiness,
    chatRouteRegistry: ChatRouteRegistry,
    dictationSessions: DictationSessions,
    private val androidMicrophonePermission: AndroidMicrophonePermission,
    cameraCaptures: CameraCaptures,
) : ViewModel() {
    private val cwd: String = savedStateHandle.get<String>("cwd")!!
    private val routeId: String = savedStateHandle.get<String>("route-id")!!
    private val projects: StateFlow<ProjectChatsState> = projectChats.state
    private val conversation: Result<ProjectSession, String> = projectChats.context(cwd)
    private val chat: Result<StateFlow<ProjectSessionState>, String> = conversation.map { it.state }
    private val route: Result<StateFlow<ChatRouteState>, String> = chatRouteRegistry[routeId].map { it.state }
    private val attachmentSession: ChatAttachmentSession = ChatAttachmentSession(viewModelScope, conversation, cameraCaptures)
    private val dictation: DictationSession = dictationSessions.create()
    private val setup: StateFlow<SetupStatus> = setupReadiness.state
    private val dependencies: Flow<Result<ChatDependencies, String>> = chat.flatMap { chat ->
        route.map { route ->
            combine(chat, projects, route) { currentChat, currentSessions, currentRoute ->
                val current: Result<ChatDependencies, String> = Result.Success(chatDependencies(currentChat, currentSessions, currentRoute))
                current
            }
        }
    }.getOrElse { flowOf(Result.Failure(it)) }
    private val mutableState = MutableStateFlow(ChatUiState(
        draft = ChatDraftState(
            prompt = ChatDraftPrompt(savedStateHandle["prompt"] ?: "",
                TextRange(savedStateHandle["selectionStart"] ?: 0, savedStateHandle["selectionEnd"] ?: 0)).withClampedSelection(),
            attachments = savedStateHandle.get<ArrayList<String>>("attachments").orEmpty()
                .chunked(2).map { ChatImage(it[0], it[1]) },
        ),
        dependencies = screenDependencies(currentDependencies(), attachmentSession.state.value, dictation.state.value, setup.value is SetupReady),
    ))
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(dependencies, attachmentSession.state, dictation.state, setup) { context, attachment, dictation, setup ->
                screenDependencies(context, attachment, dictation, setup is SetupReady)
            }.collect { observed ->
                mutableState.update { it.copy(dependencies = observed) }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictation.events.collect { event ->
                if (currentState().canDictate) editPrompt(mutableState.value.draft.prompt.insertDictation(event.text))
            }
        }
        viewModelScope.launch {
            state.map { it.canDictate }.distinctUntilChanged().collect(dictation::setEnabled)
        }
        viewModelScope.launch {
            val chat = chat.getOrElse { return@launch }
            chat.map { it.chat.rejectedPrompt }.distinctUntilChanged().collect { rejected ->
                val current = mutableState.value.draft
                if (rejected != null && current.prompt.text.isEmpty() && current.attachments.isEmpty()) {
                    val prompt = ChatDraftPrompt(rejected.text, TextRange(rejected.text.length))
                    saveDraft(ChatDraftState(prompt, rejected.images.toList()))
                }
            }
        }
    }

    private fun currentDependencies(): Result<ChatDependencies, String> = chat.flatMap { chat ->
        route.map { route -> chatDependencies(chat.value, projects.value, route.value) }
    }

    private fun screenDependencies(
        context: Result<ChatDependencies, String>,
        attachment: ChatAttachmentState,
        dictation: DictationState,
        setupReady: Boolean,
    ): ChatScreenDependencies = when (context) {
        is Result.Success -> ChatScreenDependencies(
            chat = context.value.chat,
            route = context.value.route,
            projectName = context.value.sessions.projects.projects.find { it.cwd == cwd }?.name,
            selected = context.value.sessions.chat.cwd == cwd,
            setupReady = setupReady,
            available = context.value.available,
            pending = context.value.pending,
            scheduled = context.value.scheduled,
            attachment = attachment,
            dictation = dictation,
        )
        is Result.Failure -> ChatScreenDependencies(contextError = context.error,
            setupReady = setupReady, attachment = attachment, dictation = dictation)
    }

    private fun currentState(): ChatUiState = mutableState.value.copy(dependencies =
        screenDependencies(currentDependencies(), attachmentSession.state.value, dictation.state.value, setupReadiness.canProceed()))

    suspend fun loadOlder() {
        val current = currentDependencies().getOrElse { return }
        if (setupReadiness.canProceed() &&
            current.sessions.chat.cwd == cwd && !current.route.loading && !current.route.setupRequired) conversation.getOrElse { return }.loadOlder().getOrElse { return }
    }

    fun pickedImage(uri: Uri) = attachmentSession.pickedImage(uri, ::addAttachment)
    fun cameraResult(path: String, taken: Boolean) = attachmentSession.cameraResult(path, taken, ::addAttachment)
    fun requestCamera(): CameraCapture? = attachmentSession.requestCamera()
    fun imagePickerLaunchFailed(message: String?) = attachmentSession.imagePickerLaunchFailed(message)
    fun cameraLaunchFailed(path: String, message: String?) = attachmentSession.cameraLaunchFailed(path, message)
    fun enter() = attachmentSession.enter()

    fun leave(discardSession: Boolean = false, recreating: Boolean = false) {
        attachmentSession.leave(discardSession, recreating)
        if (recreating && !discardSession) return
        if (discardSession) saveDraft(ChatDraftState())
        dictation.cancel()
    }

    fun editPrompt(prompt: ChatDraftPrompt) = saveDraft(mutableState.value.draft.copy(prompt = prompt.withClampedSelection()))

    fun removeAttachment(image: ChatImage) {
        val current = mutableState.value.draft
        saveDraft(current.copy(attachments = current.attachments.filterNot { it.path == image.path }))
    }

    private fun addAttachment(image: ChatImage) {
        val current = mutableState.value.draft
        saveDraft(current.copy(attachments = current.attachments + image))
    }

    private fun saveDraft(next: ChatDraftState) {
        if (mutableState.value.draft == next) return
        savedStateHandle["prompt"] = next.prompt.text
        savedStateHandle["selectionStart"] = next.prompt.selection.start
        savedStateHandle["selectionEnd"] = next.prompt.selection.end
        savedStateHandle["attachments"] = ArrayList(next.attachments.flatMap { listOf(it.path, it.mimeType) })
        mutableState.update { it.copy(draft = next) }
    }

    private fun clearDraftIfCurrent(snapshot: ChatDraftState) {
        if (mutableState.value.draft === snapshot) saveDraft(ChatDraftState())
    }

    fun toggleDictation() {
        val enabled = currentState().canDictate
        dictation.setEnabled(enabled)
        if (!enabled) return
        dictation.toggle(androidMicrophonePermission.granted())
    }

    fun setDictationResumed(resumed: Boolean) {
        dictation.setEnabled(currentState().canDictate)
        dictation.setResumed(resumed)
    }

    fun canSubmit(): Boolean = currentState().canSubmit

    suspend fun submit(): Boolean {
        val submitted = mutableState.value.draft
        return runQueuedOperation(ChatOperation.Send) {
            val current = currentState()
            if (current.draft !== submitted || !current.canSubmitPrompt()) return@runQueuedOperation false
            val target = conversation.getOrElse { return@runQueuedOperation false }
            mutableState.update { it.copy(operationError = null) }
            submitDraft(target, submitted, ProjectSession::send)
        }
    }

    suspend fun steer(): Boolean {
        val submitted = mutableState.value.draft
        return runQueuedOperation(ChatOperation.Steer) {
            val current = currentState()
            if (current.draft !== submitted || !current.canSteerPrompt()) return@runQueuedOperation false
            val target = conversation.getOrElse { return@runQueuedOperation false }
            mutableState.update { it.copy(operationError = null) }
            submitDraft(target, submitted, ProjectSession::steer)
        }
    }

    private suspend fun <T> runQueuedOperation(operation: ChatOperation, run: suspend () -> T): T {
        val queued = QueuedChatOperation(operation)
        mutableState.update { it.copy(queuedOperations = it.queuedOperations + queued) }
        try {
            state.first { it.queuedOperations.firstOrNull() === queued }
            return run()
        } finally {
            mutableState.update { it.copy(queuedOperations = it.queuedOperations - queued) }
        }
    }

    private suspend fun submitDraft(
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
            mutableState.update { it.copy(operationError = result.error) }
            false
        }
    }

    fun stop() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!currentState().canStopConversation()) return@launch
            val target = conversation.getOrElse { return@launch }
            mutableState.update { it.copy(stopping = it.stopping + 1, operationError = null) }
            try {
                recordResult(target.control(ChatControl.Stop))
            } finally {
                mutableState.update { it.copy(stopping = it.stopping - 1) }
            }
        }
    }

    fun clearChat() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (dictation.state.value.busy) return@launch
            val original = mutableState.value.draft
            runQueuedOperation(ChatOperation.Clear) {
                if (!currentState().canClearConversation()) return@runQueuedOperation
                val target = conversation.getOrElse { return@runQueuedOperation }
                mutableState.update { it.copy(operationError = null) }
                if (!recordResult(target.control(ChatControl.Clear))) return@runQueuedOperation
                val clearId = UUID.randomUUID().toString()
                mutableState.update { it.copy(lastClearId = clearId) }
                dictation.cancel()
                attachmentSession.discard()
                clearDraftIfCurrent(original)
            }
        }
    }

    override fun onCleared() {
        attachmentSession.close()
        dictation.cancel()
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
