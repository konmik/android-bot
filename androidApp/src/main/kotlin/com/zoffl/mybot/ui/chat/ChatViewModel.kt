package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import com.zoffl.mybot.utils.restartableLoadOperation

import com.zoffl.mybot.chat.ChatActions

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import android.net.Uri
import com.zoffl.mybot.chat.ChatImages
import com.zoffl.mybot.device.DeviceState
import com.zoffl.mybot.settings.ProviderState
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.search.SearchState
import com.zoffl.mybot.readiness.setupReadiness
import com.zoffl.mybot.readiness.Readiness
import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.projects.ProjectSessionsState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.SendChatImages
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.zoffl.mybot.chat.ChatProjects
import kotlinx.coroutines.CancellationException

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
    val changingSession: Boolean = false,
    val composer: ChatComposerState = ChatComposerState(),
)

data class ChatRouteState(
    val sessionId: String? = null,
    val loading: Boolean = true,
    val setupRequired: Boolean = false,
    val error: String? = null,
)

class ChatRouteViewModel(
    private val providers: StateFlow<ProviderState>,
    private val device: StateFlow<DeviceState>,
    private val credentials: StateFlow<CredentialStatus>,
    private val search: StateFlow<SearchState>,
    private val projectId: String?,
    private val sessions: ChatProjects,
    private val loadSearch: suspend () -> Result<Unit, String>,
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChatRouteState(sessionId = savedState.get<String>("session-id").takeIf { (setupReadiness(providers.value, device.value, credentials.value, search.value) is Readiness.Ready) }))
    val state = mutableState.asStateFlow()
    private var entered = false
    private var clearing = false
    private val loadSelection = viewModelScope.restartableLoadOperation<String?, String>(
        load = load@{
            if (state.value.setupRequired) Result.Success(null)
            else {
                loadSearch().handleFailure { return@load Result.Failure(it) }
                setupReadiness(providers, device, credentials, search).first { it is Readiness.Ready }
                sessions.select(projectId).map { sessions.state.value.chat.sessionId }
            }
        },
        exceptionToFailure = { it.message ?: "Could not open the project." },
        onResult = { result ->
            if (!state.value.setupRequired) when (result) {
                is Result.Success -> {
                    savedState["session-id"] = result.value
                    mutableState.value = ChatRouteState(result.value, loading = false)
                }
                is Result.Failure -> mutableState.value = ChatRouteState(loading = false, error = result.error)
            }
        },
    )

    init {
        viewModelScope.launch {
            setupReadiness(providers, device, credentials, search).collect { readiness ->
                if (readiness is Readiness.Ready) entered = true
                else if (entered) {
                    mutableState.update { it.copy(setupRequired = true, loading = false) }
                    loadSelection()
                }
            }
        }
    }

    fun resume() {
        if (state.value.setupRequired || clearing) return
        mutableState.update { it.copy(loading = true, error = null) }
        loadSelection()
    }

    fun clear() {
        if (state.value.loading || state.value.setupRequired || clearing) return
        clearing = true
        mutableState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                sessions.clear().handleFailure { mutableState.update { state -> state.copy(loading = false, error = it) }; return@launch }
                savedState["session-id"] = sessions.state.value.chat.sessionId
                mutableState.update { it.copy(sessionId = sessions.state.value.chat.sessionId, loading = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(loading = false, error = error.message ?: "Could not clear the chat.") }
            } finally { clearing = false }
        }
    }
}

data class CameraCapture(val path: String, val sessionId: String?)

data class ChatComposerLaunch(val sessionId: String?, val projectId: String?)

class ChatViewModel(
    private val savedState: SavedStateHandle,
    private val sessionId: String?,
    private val sessions: StateFlow<ProjectSessionsState>,
    private val providers: StateFlow<ProviderState>,
    private val device: StateFlow<DeviceState>,
    private val credentials: StateFlow<CredentialStatus>,
    private val search: StateFlow<SearchState>,
    private val projectId: String? = null,
    private val actions: ChatActions,
) : ViewModel() {
    private val draft = ChatDraft(savedState)
    private val mutableState = MutableStateFlow(ChatUiState(composer = ChatComposerState(prompt = draft.state.value.prompt, attachments = draft.state.value.attachments)))
    val state = mutableState.asStateFlow()
    private var composer: ChatComposerState
        get() = mutableState.value.composer
        set(value) { mutableState.update { it.copy(composer = value) } }

    private val attachmentSession = ChatAttachmentSession(savedState, sessionId, viewModelScope) { image ->
        draft.save(composer.prompt, composer.attachments + image)
    }
    private var observedRejectedPrompt: ChatPrompt? = null

    init {
        viewModelScope.launch {
            attachmentSession.state.collect { value ->
                composer = composer.copy(importingImage = value.importingImage,
                    attachmentError = value.attachmentError, attachmentRequest = value.attachmentRequest)
            }
        }
        publishSession(sessions.value)
        viewModelScope.launch { draft.state.collect { value -> composer = composer.copy(prompt = value.prompt, attachments = value.attachments) } }
        viewModelScope.launch { sessions.collect(::publishSession) }
    }

    private fun publishSession(app: ProjectSessionsState) {
        val project = app.projects.projects.find { it.id == projectId }
        mutableState.update { it.copy(chat = if (app.chat.sessionId == sessionId) app.chat else it.chat,
            projectName = project?.name,
            sessionId = sessionId,
            canAttachImages = actions.sendImages != null) }
        if (app.chat.sessionId == sessionId && observedRejectedPrompt != app.chat.rejectedPrompt) {
            observedRejectedPrompt = app.chat.rejectedPrompt
            receiveRejectedPrompt(app.chat.rejectedPrompt)
        }
    }

    fun loadOlder() {
        if ((setupReadiness(providers.value, device.value, credentials.value, search.value) is Readiness.Ready) && sessions.value.chat.sessionId == sessionId && !state.value.changingSession) actions.loadOlder()
    }

    fun pickedImage(uri: Uri?, images: ChatImages) = attachmentSession.pickedImage(uri, images)
    fun cameraResult(taken: Boolean, images: ChatImages) = attachmentSession.cameraResult(taken, images)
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
        composer = composer.copy(dictating = false, dictationError = null)
    }

    fun editPrompt(value: TextFieldValue) {
        composer = composer.copy(prompt = value)
        saveDraft()
    }

    fun removeAttachment(image: ChatImage) {
        composer = composer.copy(attachments = composer.attachments.filterNot { it.path == image.path })
        saveDraft()
    }

    fun receiveRejectedPrompt(prompt: ChatPrompt?) {
        if (prompt == null || composer.prompt.text.isNotEmpty() || composer.attachments.isNotEmpty()) return
        composer = composer.copy(prompt = TextFieldValue(prompt.text, TextRange(prompt.text.length)),
            attachments = prompt.images)
        saveDraft()
    }

    fun receiveTranscript(text: String) = editPrompt(composer.prompt.insertDictation(text))

    fun setDictationBusy(busy: Boolean) {
        composer = composer.copy(dictating = busy,
            dictationError = if (busy) null else composer.dictationError)
    }

    fun showDictationError(message: String) {
        composer = composer.copy(dictationError = message)
    }

    fun setSessionStatus(changing: Boolean, error: String?) { mutableState.update { it.copy(changingSession = changing, notice = error) } }

    fun canSubmit(): Boolean {
        val ui = state.value
        return (setupReadiness(providers.value, device.value, credentials.value, search.value) is Readiness.Ready) && sessions.value.chat.sessionId == sessionId &&
            !ui.changingSession && !composer.importingImage && !composer.dictating &&
            ui.chat.phase == ChatPhase.Ready && !ui.chat.selectingModel &&
            (composer.prompt.text.isNotBlank() || composer.attachments.isNotEmpty())
    }

    fun submit(): Boolean {
        if (!canSubmit()) return false
        val sent = actions.sendImages?.invoke(composer.prompt.text, composer.attachments)
            ?: run { actions.send(composer.prompt.text); true }
        if (sent) {
            composer = composer.copy(prompt = TextFieldValue(), attachments = emptyList())
            saveDraft()
        }
        return sent
    }

    fun beginPicker(targetSession: String?) = attachmentSession.beginPicker(targetSession)
    fun takePickerSession(): String? = attachmentSession.takePickerSession()
    fun beginCamera(path: String, targetSession: String?) = attachmentSession.beginCamera(path, targetSession)
    fun takeCameraCapture(): CameraCapture? = attachmentSession.takeCameraCapture()
    fun showAttachmentError(message: String) = attachmentSession.showAttachmentError(message)
    fun importImage(scope: CoroutineScope, targetSession: String, intermediate: File? = null, load: suspend () -> Result<ChatImage, String>) =
        attachmentSession.importImage(scope, targetSession, intermediate, load)

    private fun saveDraft() = draft.save(composer.prompt, composer.attachments)

    override fun onCleared() = attachmentSession.close()
}
