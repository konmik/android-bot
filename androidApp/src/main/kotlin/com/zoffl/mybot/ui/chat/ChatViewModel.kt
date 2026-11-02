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
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import kotlinx.coroutines.launch
import com.zoffl.mybot.stateful.projects.ProjectChats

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
    val canDictate: Boolean = false,
    val dictation: DictationUiState = DictationUiState(),
    val changingSession: Boolean = false,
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
    readiness: SetupReadiness,
    sessions: ProjectChats,
    search: StoredWebSearch,
    savedState: SavedStateHandle = SavedStateHandle(),
    routes: ChatRouteRegistry,
) : ViewModel() {
    private val routeId: String = savedState.get<String>("route-id")
        ?: UUID.randomUUID().toString().also { savedState["route-id"] = it }
    private val route = routes.create(routeId, viewModelScope) {
        DefaultChatRoute(readiness, savedState.get<String>("project-id"), sessions, search::load, savedState, viewModelScope, routeId)
    }
    val state: StateFlow<ChatRouteState> = route.state

    fun resume() = route.resume()
}

private data class ChatDependencies(val chat: ChatState, val sessions: ProjectChatsState, val route: ChatRouteState)

private data class ChatOperationState(val requestDictationPermission: Boolean = false, val submitting: Boolean = false)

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
    private var permissionRequest: Any? = null
    private val acceptsImages = conversation.map { it.acceptsImages() }.getOrElse { false }
    private val attachmentSession = ChatAttachmentSession(savedState, sessionId, viewModelScope,
        onImage = { image -> draft.save(composer.prompt, composer.attachments + image) },
        importAttachment = images::import,
    )
    private val setup = readiness.state
    private val dependencies: Flow<Result<ChatDependencies, String>> = chat.flatMap { chat ->
        route.map { route ->
            combine(chat, this.sessions, route) { currentChat, currentSessions, currentRoute ->
                val current: Result<ChatDependencies, String> = Result.Success(ChatDependencies(currentChat.chat, currentSessions, currentRoute))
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
        route.map { route -> ChatDependencies(chat.value.chat, sessions.value, route.value) }
    }

    private fun screenState(context: Result<ChatDependencies, String>, draft: ChatDraftState,
        attachment: ChatAttachmentState, dictation: ChatDictationState, setup: SetupStatus): Result<ChatUiState, String> = context.map { context ->
        val composer = composerState(draft, attachment, dictation.session)
        ChatUiState(
            chat = context.chat, projectName = context.sessions.projects.projects.find { it.id == projectId }?.name,
            sessionId = sessionId, canAttachImages = acceptsImages,
            changingSession = context.route.loading, notice = context.route.error,
            composer = composer,
            canDictate = canDictate(context.chat, context.sessions.chat.sessionId == sessionId, context.route, setup is SetupReady),
            dictation = DictationUiState(dictation.session.phase,
                dictation.operation.requestDictationPermission && dictation.session.phase == DictationPhase.AwaitingPermission),
            canSubmit = !dictation.operation.submitting && canSubmit(context.chat, context.sessions.chat.sessionId == sessionId, setup is SetupReady, context.route, composer),
        )
    }

    suspend fun loadOlder() {
        val current = currentDependencies().getOrElse { return }
        if (readiness.canProceed() &&
            current.sessions.chat.sessionId == sessionId && !current.route.loading && !current.route.setupRequired) conversation.getOrElse { return }.loadOlder()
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
        clearPermissionRequest()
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
        selected && !route.loading && !route.setupRequired && chat.phase != ChatPhase.Failed && ready

    private fun currentDictationEnabled(): Boolean {
        val current = currentDependencies().getOrElse { return false }
        return canDictate(current.chat, current.sessions.chat.sessionId == sessionId, current.route,
            readiness.canProceed())
    }

    private fun setDictationEnabled(enabled: Boolean) {
        dictation.setEnabled(enabled)
        if (!enabled) clearPermissionRequest()
    }

    fun toggleDictation() {
        val enabled = currentDictationEnabled()
        setDictationEnabled(enabled)
        if (!enabled) return
        permissionRequest = dictation.toggle(microphone.granted())
        operations.update { it.copy(requestDictationPermission = permissionRequest != null) }
    }

    fun dictationPermissionResult(granted: Boolean) {
        val request = permissionRequest ?: return
        val enabled = currentDictationEnabled()
        setDictationEnabled(enabled)
        if (!enabled) return
        clearPermissionRequest()
        dictation.permissionResult(request, granted)
    }

    fun consumeDictationPermissionRequest() {
        operations.update { it.copy(requestDictationPermission = false) }
    }

    fun setDictationResumed(resumed: Boolean) {
        setDictationEnabled(currentDictationEnabled())
        dictation.setResumed(resumed)
    }

    private fun clearPermissionRequest() {
        permissionRequest = null
        operations.update { it.copy(requestDictationPermission = false) }
    }

    private fun canSubmit(chat: ChatState, selected: Boolean, ready: Boolean,
        route: ChatRouteState, composer: ChatComposerState): Boolean =
        ready && selected && !route.loading && !route.setupRequired &&
            !composer.importingImage && !composer.dictating && chat.phase == ChatPhase.Ready &&
            (composer.prompt.text.isNotBlank() || composer.attachments.isNotEmpty())

    private fun currentCanSubmit(): Boolean {
        val current = currentDependencies().getOrElse { return false }
        return canSubmit(current.chat, current.sessions.chat.sessionId == sessionId,
            readiness.canProceed(), current.route, composer)
    }

    fun canSubmit(): Boolean = !operations.value.submitting && currentCanSubmit()

    suspend fun submit(): Boolean {
        val previous = operations.getAndUpdate { if (it.submitting) it else it.copy(submitting = true) }
        if (previous.submitting) return false
        try {
            if (!currentCanSubmit()) return false
            val submitted = draft.state.value
            val sent = conversation.getOrElse { return false }.send(ChatPrompt(submitted.prompt.text, submitted.attachments))
            if (sent && draft.state.value === submitted) {
                composer = composer.copy(prompt = TextFieldValue(), attachments = emptyList())
            }
            return sent
        } finally {
            operations.update { it.copy(submitting = false) }
        }
    }

    override fun onCleared() {
        attachmentSession.close()
        dictation.cancel()
    }
}
