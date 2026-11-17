package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.chat.StoredChatImages
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.Result


import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import android.net.Uri
import java.util.UUID
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.readiness.SetupReady
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.SessionAvailability

data class ChatComposerState(
    val prompt: TextFieldValue = TextFieldValue(),
    val attachments: List<ChatImage> = emptyList(),
    val importingImage: Boolean = false,
    val attachmentError: String? = null,
    val dictating: Boolean = false,
    val dictationError: String? = null,
    val attachmentRequest: AttachmentRequest? = null,
)

sealed interface AttachmentRequest {
    data object Picker : AttachmentRequest
    data class Camera(val uri: String) : AttachmentRequest
}

data class ChatUiState(
    val chat: ChatState = ChatState(),
    val notice: String? = null,
    val projectName: String? = null,
    val sessionId: String? = null,
    val canAttachImages: Boolean = false,
    val canSubmit: Boolean = false,
    val canSteer: Boolean = false,
    val canStop: Boolean = false,
    val canClear: Boolean = false,
    val canDictate: Boolean = false,
    val dictation: DictationUiState = DictationUiState(),
    val changingSession: Boolean = false,
    val selected: Boolean = false,
    val scheduled: Int = 0,
    val composer: ChatComposerState = ChatComposerState(),
)

data class ChatRouteState(
    val sessionId: String? = null,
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

private data class ChatDependencies(val chat: ChatState, val sessions: ProjectChatsState, val route: ChatRouteState,
    val scheduled: Int, val pending: Boolean, val available: Boolean)

private data class ChatOperationState(val action: ChatOperation? = null, val error: String? = null)

private enum class ChatOperation { Send, Steer, Stop, Clear }

private data class ChatDictationState(val session: DictationState, val operation: ChatOperationState)

data class CameraCapture(val path: String, val sessionId: String?)
data class ChatComposerLaunch(val sessionId: String, val projectId: String?, val routeId: String)

class ChatViewModel(
    savedState: SavedStateHandle,
    sessions: ProjectChats,
    private val readiness: SetupReadiness,
    routes: ChatRouteRegistry,
    dictations: DictationSessions,
    private val microphone: AndroidMicrophonePermission,
    images: StoredChatImages,
) : ViewModel() {
    private val dictation = dictations.create()
    private val sessionId = savedState.get<String>("session-id")!!
    private val projectId = savedState.get<String>("project-id")
    private val sessions = sessions.state
    private val conversation = sessions.context(sessionId)
    private val chat = conversation.map { it.state }
    private val route = routes[savedState.get<String>("route-id")!!].map { it.state }
    private val draft = ChatDraft(savedState)
    private val operations = MutableStateFlow(ChatOperationState())
    private val acceptsImages = conversation is Result.Success
    private val attachmentSession = ChatAttachmentSession(savedState, sessionId, viewModelScope, draft, images)
    private val setup = readiness.state
    private val dependencies: Flow<Result<ChatDependencies, String>> = chat.flatMap { chat ->
        route.map { route ->
            combine(chat, this.sessions, route) { currentChat, currentSessions, currentRoute ->
                val current: Result<ChatDependencies, String> = Result.Success(ChatDependencies(currentChat.chat, currentSessions, currentRoute,
                    currentChat.scheduled, currentChat.pending, currentChat.availability == SessionAvailability.Open))
                current
            }
        }
    }.getOrElse { flowOf(Result.Failure(it)) }
    val state: StateFlow<Result<ChatUiState, String>> = combine(dependencies, draft.state, attachmentSession.state, combine(dictation.state, operations, ::ChatDictationState), setup, ::screenState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            screenState(currentDependencies(), draft.state.value, attachmentSession.state.value, ChatDictationState(dictation.state.value, operations.value), setup.value))
    private var composer: ChatComposerState
        get() = composerState(draft.state.value, attachmentSession.state.value, dictation.state.value)
        set(value) {
            val next = ChatDraftState(value.prompt, value.attachments)
            if (draft.state.value != next) draft.save(next.prompt, next.attachments)
        }
    private var observedRejectedPrompt: ChatPrompt? = null

    init {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictation.events.collect { event ->
                if (currentDictationEnabled()) editPrompt(composer.prompt.insertDictation(event.text))
            }
        }
        viewModelScope.launch {
            combine(dependencies, setup) { current, setup ->
                current.map { canDictate(it.chat, it.sessions.chat.sessionId == sessionId, it.route, setup is SetupReady) }.getOrElse { false }
            }.distinctUntilChanged().collect(::setDictationEnabled)
        }
        viewModelScope.launch {
            val chat = chat.getOrElse { return@launch }
            chat.collect { value ->
                if (observedRejectedPrompt != value.chat.rejectedPrompt) {
                    observedRejectedPrompt = value.chat.rejectedPrompt
                    receiveRejectedPrompt(value.chat.rejectedPrompt)
                }
            }
        }
    }

    private fun composerState(draft: ChatDraftState, attachment: ChatAttachmentState, dictation: DictationState) =
        ChatComposerState(prompt = draft.prompt, attachments = draft.attachments,
            importingImage = attachment.importingImage, attachmentError = attachment.attachmentError,
            attachmentRequest = attachment.attachmentRequest, dictating = dictation.busy,
            dictationError = dictation.error)

    private fun currentDependencies(): Result<ChatDependencies, String> = chat.flatMap { chat ->
        route.map { route -> ChatDependencies(chat.value.chat, sessions.value, route.value, chat.value.scheduled,
            chat.value.pending, chat.value.availability == SessionAvailability.Open) }
    }

    private fun screenState(context: Result<ChatDependencies, String>, draft: ChatDraftState,
        attachment: ChatAttachmentState, dictation: ChatDictationState, setup: SetupStatus): Result<ChatUiState, String> = context.map { context ->
        val composer = composerState(draft, attachment, dictation.session)
        ChatUiState(
            chat = context.chat, projectName = context.sessions.projects.projects.find { it.id == projectId }?.name,
            sessionId = sessionId, canAttachImages = acceptsImages && dictation.operation.action == null && context.chat.pendingControl == null,
            changingSession = context.route.loading, notice = context.route.error ?: dictation.operation.error,
            selected = context.sessions.chat.sessionId == sessionId, scheduled = context.scheduled,
            composer = composer,
            canDictate = dictation.operation.action != ChatOperation.Clear && canDictate(context.chat, context.sessions.chat.sessionId == sessionId, context.route, setup is SetupReady),
            dictation = DictationUiState(dictation.session.phase),
            canSubmit = context.available && context.scheduled == 0 && !context.pending && dictation.operation.action == null && canSubmit(context.chat, context.sessions.chat.sessionId == sessionId, setup is SetupReady, context.route, composer),
            canSteer = dictation.operation.action == null && canSubmit(context.chat, context.sessions.chat.sessionId == sessionId, setup is SetupReady, context.route, composer, ChatOperation.Steer),
            canStop = dictation.operation.action == null && canControl(context, composer, ChatControl.Stop),
            canClear = dictation.operation.action == null && canControl(context, composer, ChatControl.Clear),
        )
    }

    suspend fun loadOlder() {
        val current = currentDependencies().getOrElse { return }
        if (readiness.canProceed() &&
            current.sessions.chat.sessionId == sessionId && !current.route.loading && !current.route.setupRequired) conversation.getOrElse { return }.loadOlder().getOrElse { return }
    }

    fun pickedImage(uri: Uri?) = attachmentSession.pickedImage(uri)
    fun cameraResult(taken: Boolean) = attachmentSession.cameraResult(taken)
    fun requestCamera(context: Context, targetSession: String?) = attachmentSession.requestCamera(context, targetSession)
    fun requestImagePicker(targetSession: String?) = attachmentSession.requestImagePicker(targetSession)
    fun consumeAttachmentRequest(request: AttachmentRequest) = attachmentSession.consumeAttachmentRequest(request)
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
        composer = composer.copy(prompt = value)
    }

    fun removeAttachment(image: ChatImage) {
        composer = composer.copy(attachments = composer.attachments.filterNot { it.path == image.path })
    }

    fun receiveRejectedPrompt(prompt: ChatPrompt?) {
        if (prompt == null || composer.prompt.text.isNotEmpty() || composer.attachments.isNotEmpty()) return
        composer = composer.copy(prompt = TextFieldValue(prompt.text, TextRange(prompt.text.length)),
            attachments = prompt.images)
    }

    private fun canDictate(chat: ChatState, selected: Boolean, route: ChatRouteState, ready: Boolean): Boolean =
        selected && !route.loading && !route.setupRequired && chat.phase != ChatPhase.Failed && chat.pendingControl != ChatControl.Clear && ready

    private fun currentDictationEnabled(): Boolean {
        val current = currentDependencies().getOrElse { return false }
        return operations.value.action != ChatOperation.Clear && canDictate(current.chat, current.sessions.chat.sessionId == sessionId, current.route,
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

    private fun canSubmit(chat: ChatState, selected: Boolean, ready: Boolean,
        route: ChatRouteState, composer: ChatComposerState, action: ChatOperation = ChatOperation.Send): Boolean =
        ready && selected && !route.loading && !route.setupRequired && chat.pendingControl == null &&
            !composer.importingImage && !composer.dictating &&
            (if (action == ChatOperation.Send) chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready) else chat.phase == ChatPhase.Responding && chat.agentBusy) &&
            (composer.prompt.text.isNotBlank() || composer.attachments.isNotEmpty())

    private fun currentCanSubmit(action: ChatOperation = ChatOperation.Send): Boolean {
        val current = currentDependencies().getOrElse { return false }
        if (!current.available || action == ChatOperation.Send && (current.scheduled > 0 || current.pending)) return false
        return canSubmit(current.chat, current.sessions.chat.sessionId == sessionId,
            readiness.canProceed(), current.route, composer, action)
    }

    fun canSubmit(): Boolean = operations.value.action == null && currentCanSubmit()

    suspend fun submit(): Boolean = submit(ChatOperation.Send)

    suspend fun steer(): Boolean = submit(ChatOperation.Steer)

    private suspend fun submit(action: ChatOperation): Boolean {
        val previous = operations.getAndUpdate { if (it.action != null) it else it.copy(action = action, error = null) }
        if (previous.action != null) return false
        try {
            if (!currentCanSubmit(action)) return false
            val submitted = draft.state.value
            val target = conversation.getOrElse { return false }
            val prompt = ChatPrompt(submitted.prompt.text, submitted.attachments)
            val result = if (action == ChatOperation.Send) target.send(prompt) else target.steer(prompt)
            val sent = result is Result.Success
            if (result is Result.Failure) operations.update { it.copy(error = result.error) }
            if (sent && draft.state.value === submitted) {
                composer = composer.copy(prompt = TextFieldValue(), attachments = emptyList())
            }
            return sent
        } finally {
            operations.update { it.copy(action = null) }
        }
    }

    private fun canControl(current: ChatDependencies, composer: ChatComposerState, action: ChatControl): Boolean {
        if (!current.available || current.sessions.chat.sessionId != sessionId || current.route.loading || current.chat.pendingControl != null) return false
        return when (action) {
            ChatControl.Stop -> current.chat.phase == ChatPhase.Responding
            ChatControl.Clear -> current.chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) && !current.chat.agentBusy && !current.chat.loadingHistory &&
                current.scheduled == 0 && !composer.importingImage && !composer.dictating && composer.attachmentRequest == null
        }
    }

    suspend fun stop(): Boolean = control(ChatControl.Stop)

    suspend fun clearChat(): Boolean = control(ChatControl.Clear)

    private suspend fun control(action: ChatControl): Boolean = viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
        performControl(action)
    }.await()

    private suspend fun performControl(action: ChatControl): Boolean {
        val operation = if (action == ChatControl.Stop) ChatOperation.Stop else ChatOperation.Clear
        val previous = operations.getAndUpdate { if (it.action != null) it else it.copy(action = operation, error = null) }
        if (previous.action != null) return false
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
                if (draft.state.value === original) composer = composer.copy(prompt = TextFieldValue(), attachments = emptyList())
            }
            return completed
        } finally {
            operations.update { it.copy(action = null) }
        }
    }

    override fun onCleared() {
        attachmentSession.close()
        dictation.cancel()
    }
}
