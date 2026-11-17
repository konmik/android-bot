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
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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

private data class ChatOperationState(val active: ChatOperation? = null, val error: String? = null)

private enum class ChatOperation { Send, Steer, Stop, Clear }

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
    savedState: SavedStateHandle,
    sessions: ProjectChats,
    private val readiness: SetupReadiness,
    routes: ChatRouteRegistry,
    dictations: DictationSessions,
    private val microphone: AndroidMicrophonePermission,
    camera: CameraCaptures,
) : ViewModel() {
    private val cwd = savedState.get<String>("cwd")!!
    private val routeId = savedState.get<String>("route-id")!!
    private val projects = sessions.state
    private val conversation = sessions.context(cwd)
    private val chat = conversation.map { it.state }
    private val route = routes[routeId].map { it.state }
    private val draft = ChatDraft(savedState)
    private val attachmentSession = ChatAttachmentSession(savedState, cwd, viewModelScope, draft, conversation, camera)
    private val dictation = dictations.create()
    private val operations = MutableStateFlow(ChatOperationState())
    private val setup = readiness.state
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
        ChatUiState(
            chat = context.chat, projectName = context.sessions.projects.projects.find { it.cwd == cwd }?.name,
            canAttachImages = dictation.operation.active == null && context.chat.pendingControl == null,
            changingSession = context.route.loading, notice = context.route.error ?: dictation.operation.error,
            scheduled = context.scheduled,
            composer = composer,
            canDictate = dictation.operation.active != ChatOperation.Clear && canDictate(context.chat, context.sessions.chat.cwd == cwd, context.route, setup is SetupReady),
            canSubmit = dictation.operation.active == null && canSubmit(context, setup is SetupReady, composer),
            canSteer = dictation.operation.active == null && canSubmit(context, setup is SetupReady, composer, ChatOperation.Steer),
            canStop = dictation.operation.active == null && canControl(context, composer, ChatControl.Stop),
            canClear = dictation.operation.active == null && canControl(context, composer, ChatControl.Clear),
        )
    }

    suspend fun loadOlder() {
        val current = currentDependencies().getOrElse { return }
        if (readiness.canProceed() &&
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
        return operations.value.active != ChatOperation.Clear && canDictate(current.chat, current.sessions.chat.cwd == cwd, current.route,
            readiness.canProceed())
    }

    private fun setDictationEnabled(enabled: Boolean) {
        dictation.setEnabled(enabled)
    }

    fun toggleDictation() {
        val enabled = currentDictationEnabled()
        setDictationEnabled(enabled)
        if (!enabled) return
        dictation.toggle(microphone.granted())
    }

    fun setDictationResumed(resumed: Boolean) {
        setDictationEnabled(currentDictationEnabled())
        dictation.setResumed(resumed)
    }

    private fun canSubmit(current: ChatDependencies, ready: Boolean,
        composer: ChatComposerState, action: ChatOperation = ChatOperation.Send): Boolean {
        val chat = current.chat
        return current.available && ready && current.sessions.chat.cwd == cwd &&
            !current.route.loading && !current.route.setupRequired && chat.pendingControl == null &&
            !composer.importingImage && !composer.dictation.busy &&
            (action != ChatOperation.Send || current.scheduled == 0 && !current.pending) &&
            (if (action == ChatOperation.Send) chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) else chat.phase == ChatPhase.Responding && chat.agentBusy) &&
            (composer.prompt.text.isNotBlank() || composer.attachments.isNotEmpty())
    }

    private fun currentCanSubmit(action: ChatOperation = ChatOperation.Send): Boolean {
        val current = currentDependencies().getOrElse { return false }
        return canSubmit(current, readiness.canProceed(), composer, action)
    }

    fun canSubmit(): Boolean = operations.value.active == null && currentCanSubmit()

    suspend fun submit(): Boolean = submit(ChatOperation.Send)

    suspend fun steer(): Boolean = submit(ChatOperation.Steer)

    private suspend fun submit(action: ChatOperation): Boolean {
        val previous = operations.getAndUpdate { if (it.active != null) it else it.copy(active = action, error = null) }
        if (previous.active != null) return false
        try {
            if (!currentCanSubmit(action)) return false
            val submitted = draft.state.value
            val target = conversation.getOrElse { return false }
            val prompt = ChatPrompt(submitted.prompt.text, submitted.attachments)
            val result = if (action == ChatOperation.Send) target.send(prompt) else target.steer(prompt)
            val sent = result is Result.Success
            if (result is Result.Failure) operations.update { it.copy(error = result.error) }
            if (sent && draft.state.value === submitted) {
                draft.save(TextFieldValue(), emptyList())
            }
            return sent
        } finally {
            operations.update { it.copy(active = null) }
        }
    }

    private fun canControl(current: ChatDependencies, composer: ChatComposerState, action: ChatControl): Boolean {
        if (!current.available || current.sessions.chat.cwd != cwd || current.route.loading || current.chat.pendingControl != null) return false
        return when (action) {
            ChatControl.Stop -> current.chat.phase == ChatPhase.Responding
            ChatControl.Clear -> current.chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) && !current.chat.agentBusy && !current.chat.loadingHistory &&
                current.scheduled == 0 && !composer.importingImage && !composer.dictation.busy
        }
    }

    suspend fun stop(): Boolean = control(ChatControl.Stop)

    suspend fun clearChat(): Boolean = control(ChatControl.Clear)

    private suspend fun control(action: ChatControl): Boolean = viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
        performControl(action)
    }.await()

    private suspend fun performControl(action: ChatControl): Boolean {
        val operation = if (action == ChatControl.Stop) ChatOperation.Stop else ChatOperation.Clear
        val previous = operations.getAndUpdate { if (it.active != null) it else it.copy(active = operation, error = null) }
        if (previous.active != null) return false
        try {
            val current = currentDependencies().getOrElse { return false }
            if (!canControl(current, composer, action)) return false
            val original = draft.state.value
            val result = conversation.getOrElse { return false }.control(action)
            val completed = result is Result.Success
            if (result is Result.Failure) operations.update { it.copy(error = result.error) }
            if (completed && action == ChatControl.Clear) {
                dictation.cancel()
                attachmentSession.discard()
                if (draft.state.value === original) draft.save(TextFieldValue(), emptyList())
            }
            return completed
        } finally {
            operations.update { it.copy(active = null) }
        }
    }

    override fun onCleared() {
        attachmentSession.close()
        dictation.cancel()
    }
}
