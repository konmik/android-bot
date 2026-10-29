package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse
import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatImages
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ChatAttachmentState(
    val importingImage: Boolean = false,
    val attachmentError: String? = null,
    val attachmentRequest: AttachmentRequest? = null,
)

class ChatAttachmentSession(
    private val savedState: SavedStateHandle,
    private val sessionId: String?,
    private val viewModelScope: CoroutineScope,
    private val onImage: (ChatImage) -> Unit,
) {
    private val mutableState = MutableStateFlow(ChatAttachmentState())
    val state = mutableState.asStateFlow()
    private var composer: ChatAttachmentState
        get() = mutableState.value
        set(value) { mutableState.value = value }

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
            val capture = CameraCaptures(context).create().getOrElse { takeCameraCapture(); showAttachmentError(it); return }
            file = capture.first
            beginCamera(file.absolutePath, targetSession)
            val uri = capture.second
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
        }
        composer = composer.copy(importingImage = false, attachmentError = null, attachmentRequest = null)
    }

    fun beginPicker(targetSession: String?) {
        savedState["pickerSession"] = targetSession
    }

    @IgnorableReturnValue
    fun takePickerSession(): String? = savedState.get<String>("pickerSession").also {
        savedState["pickerSession"] = null
    }

    fun beginCamera(path: String, targetSession: String?) {
        savedState["cameraPath"] = path
        savedState["cameraSession"] = targetSession
    }

    @IgnorableReturnValue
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

    fun importImage(scope: CoroutineScope, targetSession: String, intermediate: File? = null, load: suspend () -> Result<ChatImage, String>) {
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
                val image = load().getOrElse { if (importRequest === request) composer = composer.copy(attachmentError = it); return@launch }
                if (active && importRequest === request) {
                    onImage(image)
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

    fun close() {
        active = false
        importRequest = null
        importJob?.cancel()
        takeCameraCapture()?.let { File(it.path).delete() }
    }
}
