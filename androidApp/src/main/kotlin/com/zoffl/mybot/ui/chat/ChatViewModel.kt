package com.zoffl.mybot.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.zoffl.mybot.chat.ChatImages
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.SendChatImages
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class ChatComposerState(
    val prompt: TextFieldValue = TextFieldValue(),
    val attachments: List<ChatImage> = emptyList(),
    val importingImage: Boolean = false,
    val attachmentError: String? = null,
    val dictating: Boolean = false,
    val dictationError: String? = null,
    val attachmentRequest: AttachmentRequest? = null,
)

internal sealed interface AttachmentRequest {
    data object Picker : AttachmentRequest
    data class Camera(val uri: String) : AttachmentRequest
}

internal data class ChatUiState(
    val chat: ChatState = ChatState(),
    val notice: String? = null,
    val projectName: String? = null,
    val sessionId: String? = null,
    val changingProject: Boolean = false,
    val appName: String = "Assistant",
    val canAttachImages: Boolean = false,
    val composer: ChatComposerState = ChatComposerState(),
)

internal data class ChatRouteState(val sessionId: String? = null)

internal class ChatRouteViewModel(service: AppStateService, private val projectId: String?) : ViewModel() {
    private fun session(app: AppState) = ChatRouteState(
        app.projects.projects.find { it.id == projectId }?.sessionId ?: app.chat.sessionId)
    private val mutableState = MutableStateFlow(session(service.state.value))
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch { service.state.collect { mutableState.value = session(it) } }
    }
}

internal data class ChatActions(
    val send: (String) -> Unit,
    val sendImages: SendChatImages?,
    val loadOlder: () -> Unit,
)

internal data class CameraCapture(val path: String, val sessionId: String?)

internal class ChatViewModel(
    private val savedState: SavedStateHandle,
    private val sessionId: String?,
    private val appStateService: AppStateService,
    private val projectId: String? = null,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ChatUiState(composer = ChatComposerState(
        prompt = TextFieldValue(savedState["prompt"] ?: "",
            TextRange(savedState["selectionStart"] ?: 0, savedState["selectionEnd"] ?: 0)),
        attachments = savedState.get<ArrayList<String>>("attachments").orEmpty()
            .chunked(2).map { ChatImage(it[0], it[1]) },
    )))
    val state = mutableState.asStateFlow()
    private var composer: ChatComposerState
        get() = mutableState.value.composer
        set(value) { mutableState.update { it.copy(composer = value) } }

    private lateinit var actions: ChatActions
    private var observedRejectedPrompt: ChatPrompt? = null

    init {
        publishApp(appStateService.state.value)
        viewModelScope.launch { appStateService.state.collect(::publishApp) }
    }

    private fun publishApp(app: AppState) {
        val project = app.projects.projects.find { it.id == projectId }
        mutableState.update { it.copy(chat = app.chat, notice = app.notice, projectName = project?.name,
            sessionId = project?.sessionId ?: app.chat.sessionId, changingProject = app.changingProject,
            appName = app.appName) }
        if (app.chat.sessionId == sessionId && observedRejectedPrompt != app.chat.rejectedPrompt) {
            observedRejectedPrompt = app.chat.rejectedPrompt
            receiveRejectedPrompt(app.chat.rejectedPrompt)
        }
    }

    fun bind(actions: ChatActions) {
        this.actions = actions
        mutableState.update { it.copy(canAttachImages = actions.sendImages != null) }
    }

    fun loadOlder() {
        if (appStateService.state.value.readiness.ready) actions.loadOlder()
    }

    fun pickedImage(uri: Uri?, images: ChatImages) {
        val target = takePickerSession()
        if (uri != null && target != null) importImage(viewModelScope, target) { images.import(target, uri) }
    }

    fun cameraResult(taken: Boolean, images: ChatImages) {
        val capture = takeCameraCapture()
        val file = capture?.path?.let(::File)
        val target = capture?.sessionId
        if (taken && target != null && file != null) {
            importImage(viewModelScope, target, file) { images.import(target, Uri.fromFile(file)) }
        } else file?.delete()
    }

    fun requestCamera(context: Context, targetSession: String?) {
        var file: File? = null
        try {
            file = File.createTempFile("camera-", ".jpg", context.cacheDir)
            beginCamera(file.absolutePath, targetSession)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.images", file)
            composer = composer.copy(attachmentRequest = AttachmentRequest.Camera(uri.toString()))
        } catch (failure: Exception) {
            file?.delete()
            takeCameraCapture()
            showAttachmentError(failure.message ?: "Could not open the camera.")
        }
    }

    fun requestImagePicker(targetSession: String?) {
        beginPicker(targetSession)
        composer = composer.copy(attachmentRequest = AttachmentRequest.Picker)
    }

    fun consumeAttachmentRequest(request: AttachmentRequest) {
        if (composer.attachmentRequest == request) composer = composer.copy(attachmentRequest = null)
    }

    fun imagePickerLaunchFailed(message: String?) {
        takePickerSession()
        showAttachmentError(message ?: "Could not open the image picker.")
    }

    fun cameraLaunchFailed(message: String?) {
        takeCameraCapture()?.let { File(it.path).delete() }
        showAttachmentError(message ?: "Could not open the camera.")
    }

    private var active = false
    private var importJob: Job? = null
    private var importRequest: Any? = null

    fun enter() {
        active = true
    }

    fun leave(discardSession: Boolean = false, recreating: Boolean = false) {
        if (recreating && !discardSession) return
        active = false
        importRequest = null
        importJob?.cancel()
        if (discardSession) {
            takeCameraCapture()?.let { File(it.path).delete() }
            takePickerSession()
            composer = composer.copy(prompt = TextFieldValue(), attachments = emptyList())
            saveDraft()
        }
        composer = composer.copy(importingImage = false, attachmentError = null,
            dictating = false, dictationError = null, attachmentRequest = null)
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

    fun canSubmit(): Boolean {
        val ui = state.value
        return !ui.changingProject && !composer.importingImage && !composer.dictating &&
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

    fun beginPicker(targetSession: String?) {
        savedState["pickerSession"] = targetSession
    }

    fun takePickerSession(): String? = savedState.get<String>("pickerSession").also {
        savedState["pickerSession"] = null
    }

    fun beginCamera(path: String, targetSession: String?) {
        savedState["cameraPath"] = path
        savedState["cameraSession"] = targetSession
    }

    fun takeCameraCapture(): CameraCapture? {
        val path = savedState.get<String>("cameraPath")
        val target = savedState.get<String>("cameraSession")
        savedState["cameraPath"] = null
        savedState["cameraSession"] = null
        return path?.let { CameraCapture(it, target) }
    }

    fun showAttachmentError(message: String) {
        composer = composer.copy(attachmentError = message)
    }

    fun importImage(scope: CoroutineScope, targetSession: String, intermediate: File? = null, load: suspend () -> ChatImage) {
        if (!active || targetSession != sessionId) {
            intermediate?.delete()
            return
        }
        importJob?.cancel()
        val request = Any()
        importRequest = request
        composer = composer.copy(importingImage = true, attachmentError = null)
        importJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val image = load()
                if (active && importRequest === request) {
                    composer = composer.copy(attachments = composer.attachments + image)
                    saveDraft()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (importRequest === request) composer = composer.copy(attachmentError = failure.message ?: "Could not attach the image.")
            } finally {
                intermediate?.delete()
                if (importRequest === request) {
                    importRequest = null
                    composer = composer.copy(importingImage = false)
                }
            }
        }
    }

    private fun saveDraft() {
        savedState["prompt"] = composer.prompt.text
        savedState["selectionStart"] = composer.prompt.selection.start
        savedState["selectionEnd"] = composer.prompt.selection.end
        savedState["attachments"] = ArrayList(composer.attachments.flatMap { listOf(it.path, it.mimeType) })
    }

    override fun onCleared() {
        active = false
        importRequest = null
        importJob?.cancel()
        takeCameraCapture()?.let { File(it.path).delete() }
    }
}
