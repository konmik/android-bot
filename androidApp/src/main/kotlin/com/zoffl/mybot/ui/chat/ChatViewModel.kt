package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ChatComposerState(
    val prompt: TextFieldValue = TextFieldValue(),
    val attachments: List<ChatImage> = emptyList(),
    val importingImage: Boolean = false,
    val attachmentError: String? = null,
    val dictation: DictationState = DictationState(),
)

data class ChatUiState(
    val chat: ChatState = ChatState(),
    val notice: String? = null,
    val projectName: String? = null,
    val canAttachImages: Boolean = false,
    val canSubmit: Boolean = false,
    val canSteer: Boolean = false,
    val canStop: Boolean = false,
    val canClear: Boolean = false,
    val canDictate: Boolean = false,
    val changingSession: Boolean = false,
    val scheduled: Int = 0,
    val composer: ChatComposerState = ChatComposerState(),
)

private data class ChatDependencies(val chat: ChatState, val sessions: ProjectChatsState, val route: ChatRouteState,
    val scheduled: Int, val pending: Boolean, val available: Boolean)

private data class ChatOperationState(
    val sending: Int = 0,
    val steering: Int = 0,
    val stopping: Int = 0,
    val clearing: Int = 0,
    val error: String? = null,
)

private data class ChatDictationState(val session: DictationState, val operation: ChatOperationState)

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
    savedStateHandle: SavedStateHandle,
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
    private val draft: ChatDraft = ChatDraft(savedStateHandle)
    private val attachmentSession: ChatAttachmentSession = ChatAttachmentSession(savedStateHandle, cwd, viewModelScope, draft, conversation, cameraCaptures)
    private val dictation: DictationSession = dictationSessions.create()
    private val commandQueue: Mutex = Mutex()
    private val operations: MutableStateFlow<ChatOperationState> = MutableStateFlow(ChatOperationState())
    private val setup: StateFlow<SetupStatus> = setupReadiness.state
    private val dependencies: Flow<Result<ChatDependencies, String>> = chat.flatMap { chat ->
        route.map { route ->
            combine(chat, projects, route) { currentChat, currentSessions, currentRoute ->
                val current: Result<ChatDependencies, String> = Result.Success(chatDependencies(currentChat, currentSessions, currentRoute))
                current
            }
        }
    }.getOrElse { flowOf(Result.Failure(it)) }
    val state: StateFlow<Result<ChatUiState, String>> = combine(dependencies, draft.state, attachmentSession.state, combine(dictation.state, operations, ::ChatDictationState), setup, ::screenState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            screenState(currentDependencies(), draft.state.value, attachmentSession.state.value, ChatDictationState(dictation.state.value, operations.value), setup.value))
    private val composer: ChatComposerState
        get() = composerState(draft.state.value, attachmentSession.state.value, dictation.state.value)

    init {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictation.events.collect { event ->
                if (currentDictationEnabled()) editPrompt(draft.state.value.prompt.insertDictation(event.text))
            }
        }
        viewModelScope.launch {
            combine(dependencies, setup) { current, setup ->
                current.map { canDictate(it.chat, it.sessions.chat.cwd == cwd, it.route, setup is SetupReady) }.getOrElse { false }
            }.distinctUntilChanged().collect(::setDictationEnabled)
        }
        viewModelScope.launch {
            val chat = chat.getOrElse { return@launch }
            chat.map { it.chat.rejectedPrompt }.distinctUntilChanged().collect(::receiveRejectedPrompt)
        }
    }

    private fun composerState(draft: ChatDraftState, attachment: ChatAttachmentState, dictation: DictationState) =
        ChatComposerState(prompt = draft.prompt, attachments = draft.attachments,
            importingImage = attachment.importingImage, attachmentError = attachment.attachmentError, dictation = dictation)

    private fun currentDependencies(): Result<ChatDependencies, String> = chat.flatMap { chat ->
        route.map { route -> chatDependencies(chat.value, projects.value, route.value) }
    }

    private fun screenState(context: Result<ChatDependencies, String>, draft: ChatDraftState,
        attachment: ChatAttachmentState, dictation: ChatDictationState, setup: SetupStatus): Result<ChatUiState, String> = context.map { context ->
        val composer = composerState(draft, attachment, dictation.session)
        val progress = dictation.operation
        ChatUiState(
            chat = context.chat, projectName = context.sessions.projects.projects.find { it.cwd == cwd }?.name,
            canAttachImages = progress.sending == 0 && progress.steering == 0 && progress.stopping == 0 && progress.clearing == 0 &&
                context.chat.pendingControl == null,
            changingSession = context.route.loading, notice = context.route.error ?: progress.error,
            scheduled = context.scheduled,
            composer = composer,
            canDictate = progress.clearing == 0 && canDictate(context.chat, context.sessions.chat.cwd == cwd, context.route, setup is SetupReady),
            canSubmit = progress.sending == 0 && canSubmit(context, setup is SetupReady, composer),
            canSteer = progress.steering == 0 && canSteer(context, setup is SetupReady, composer),
            canStop = progress.stopping == 0 && canStop(context),
            canClear = progress.clearing == 0 && canClear(context, composer),
        )
    }

    suspend fun loadOlder() {
        val current = currentDependencies().getOrElse { return }
        if (setupReadiness.canProceed() &&
            current.sessions.chat.cwd == cwd && !current.route.loading && !current.route.setupRequired) conversation.getOrElse { return }.loadOlder().getOrElse { return }
    }

    fun pickedImage(uri: Uri?) = attachmentSession.pickedImage(uri)
    fun cameraResult(taken: Boolean) = attachmentSession.cameraResult(taken)
    fun requestCamera(targetCwd: String?): String? = attachmentSession.requestCamera(targetCwd)
    fun requestImagePicker(targetCwd: String?) = attachmentSession.requestImagePicker(targetCwd)
    fun imagePickerLaunchFailed(message: String?) = attachmentSession.imagePickerLaunchFailed(message)
    fun cameraLaunchFailed(message: String?) = attachmentSession.cameraLaunchFailed(message)
    fun enter() = attachmentSession.enter()

    fun leave(discardSession: Boolean = false, recreating: Boolean = false) {
        attachmentSession.leave(discardSession, recreating)
        if (recreating && !discardSession) return
        if (discardSession) draft.save(TextFieldValue(), emptyList())
        dictation.cancel()
    }

    fun editPrompt(value: TextFieldValue) {
        val current = draft.state.value
        if (current.prompt != value) draft.save(value, current.attachments)
    }

    fun removeAttachment(image: ChatImage) {
        val current = draft.state.value
        val remaining = current.attachments.filterNot { it.path == image.path }
        if (remaining != current.attachments) draft.save(current.prompt, remaining)
    }

    private fun receiveRejectedPrompt(prompt: ChatPrompt?) {
        val current = draft.state.value
        if (prompt == null || current.prompt.text.isNotEmpty() || current.attachments.isNotEmpty()) return
        draft.save(TextFieldValue(prompt.text, TextRange(prompt.text.length)), prompt.images)
    }

    private fun canDictate(chat: ChatState, selected: Boolean, route: ChatRouteState, ready: Boolean): Boolean =
        selected && !route.loading && !route.setupRequired && chat.phase != ChatPhase.Failed && chat.pendingControl != ChatControl.Clear && ready

    private fun currentDictationEnabled(): Boolean {
        val current = currentDependencies().getOrElse { return false }
        return operations.value.clearing == 0 && canDictate(current.chat, current.sessions.chat.cwd == cwd, current.route,
            setupReadiness.canProceed())
    }

    private fun setDictationEnabled(enabled: Boolean) {
        dictation.setEnabled(enabled)
    }

    fun toggleDictation() {
        val enabled = currentDictationEnabled()
        setDictationEnabled(enabled)
        if (!enabled) return
        dictation.toggle(androidMicrophonePermission.granted())
    }

    fun setDictationResumed(resumed: Boolean) {
        setDictationEnabled(currentDictationEnabled())
        dictation.setResumed(resumed)
    }

    private fun canSendPrompt(current: ChatDependencies, ready: Boolean, composer: ChatComposerState): Boolean =
        current.available && ready && current.sessions.chat.cwd == cwd && !current.route.loading &&
            !current.route.setupRequired && current.chat.pendingControl == null &&
            !composer.importingImage && !composer.dictation.busy &&
            (composer.prompt.text.isNotBlank() || composer.attachments.isNotEmpty())

    private fun canSubmit(current: ChatDependencies, ready: Boolean, composer: ChatComposerState): Boolean =
        canSendPrompt(current, ready, composer) && current.scheduled == 0 && !current.pending &&
            current.chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready)

    private fun canSteer(current: ChatDependencies, ready: Boolean, composer: ChatComposerState): Boolean =
        canSendPrompt(current, ready, composer) && current.chat.phase == ChatPhase.Responding && current.chat.agentBusy

    fun canSubmit(): Boolean {
        val current = currentDependencies().getOrElse { return false }
        return operations.value.sending == 0 && canSubmit(current, setupReadiness.canProceed(), composer)
    }

    suspend fun submit(): Boolean {
        val submitted = draft.state.value
        operations.update { it.copy(sending = it.sending + 1) }
        try {
            return commandQueue.withLock {
                val current = currentDependencies().getOrElse { return false }
                val composer = composerState(submitted, attachmentSession.state.value, dictation.state.value)
                if (!canSubmit(current, setupReadiness.canProceed(), composer)) return false
                val target = conversation.getOrElse { return false }
                operations.update { it.copy(error = null) }
                completeSubmission(target.send(ChatPrompt(submitted.prompt.text, submitted.attachments)), submitted)
            }
        } finally {
            operations.update { it.copy(sending = it.sending - 1) }
        }
    }

    suspend fun steer(): Boolean {
        val submitted = draft.state.value
        operations.update { it.copy(steering = it.steering + 1) }
        try {
            return commandQueue.withLock {
                val current = currentDependencies().getOrElse { return false }
                val composer = composerState(submitted, attachmentSession.state.value, dictation.state.value)
                if (!canSteer(current, setupReadiness.canProceed(), composer)) return false
                val target = conversation.getOrElse { return false }
                operations.update { it.copy(error = null) }
                completeSubmission(target.steer(ChatPrompt(submitted.prompt.text, submitted.attachments)), submitted)
            }
        } finally {
            operations.update { it.copy(steering = it.steering - 1) }
        }
    }

    private fun completeSubmission(result: Result<Unit, String>, submitted: ChatDraftState): Boolean {
        if (!recordResult(result)) return false
        clearDraftIfCurrent(submitted)
        return true
    }

    private fun clearDraftIfCurrent(original: ChatDraftState) {
        if (draft.state.value === original) draft.save(TextFieldValue(), emptyList())
    }

    private fun recordResult(result: Result<Unit, String>): Boolean = when (result) {
        is Result.Success -> true
        is Result.Failure -> {
            operations.update { it.copy(error = result.error) }
            false
        }
    }

    private fun canControl(current: ChatDependencies): Boolean =
        current.available && current.sessions.chat.cwd == cwd && !current.route.loading && current.chat.pendingControl == null

    private fun canStop(current: ChatDependencies): Boolean =
        canControl(current) && current.chat.phase == ChatPhase.Responding

    private fun canClear(current: ChatDependencies, composer: ChatComposerState): Boolean =
        canControl(current) && current.chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) &&
            !current.chat.agentBusy && !current.chat.loadingHistory && current.scheduled == 0 &&
            !composer.importingImage && !composer.dictation.busy

    suspend fun stop(): Boolean = viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
        val current = currentDependencies().getOrElse { return@async false }
        if (!canStop(current)) return@async false
        val target = conversation.getOrElse { return@async false }
        operations.update { it.copy(stopping = it.stopping + 1, error = null) }
        try {
            recordResult(target.control(ChatControl.Stop))
        } finally {
            operations.update { it.copy(stopping = it.stopping - 1) }
        }
    }.await()

    suspend fun clearChat(): Boolean = viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
        val original = draft.state.value
        operations.update { it.copy(clearing = it.clearing + 1) }
        try {
            commandQueue.withLock {
                val current = currentDependencies().getOrElse { return@async false }
                if (!canClear(current, composer)) return@async false
                val target = conversation.getOrElse { return@async false }
                operations.update { it.copy(error = null) }
                if (!recordResult(target.control(ChatControl.Clear))) return@async false
                dictation.cancel()
                attachmentSession.discard()
                clearDraftIfCurrent(original)
                true
            }
        } finally {
            operations.update { it.copy(clearing = it.clearing - 1) }
        }
    }.await()

    override fun onCleared() {
        attachmentSession.close()
        dictation.cancel()
    }
}
