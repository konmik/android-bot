package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.flatMap
import android.net.Uri
import androidx.annotation.MainThread
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.projects.ProjectSession
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.zoffl.mybot.gateway.chat.CameraCaptures

data class ChatAttachmentState(
    val importingImage: Boolean = false,
    val attachmentError: String? = null,
)

data class CameraCapture(val path: String, val cwd: String?)

class ChatAttachmentSession(
    private val savedState: SavedStateHandle,
    private val cwd: String?,
    private val scope: CoroutineScope,
    private val conversation: Result<ProjectSession, String>,
    private val cameraCaptures: CameraCaptures,
) {
    private val mutableState = MutableStateFlow(ChatAttachmentState())
    val state = mutableState.asStateFlow()
    private var composer: ChatAttachmentState
        get() = mutableState.value
        set(value) { mutableState.value = value }

    fun pickedImage(uri: Uri?, onImported: (ChatImage) -> Unit) {
        val target = takePickerCwd()
        if (uri != null && target != null) importImage(target, uri, onImported = onImported)
    }

    fun cameraResult(taken: Boolean, onImported: (ChatImage) -> Unit) {
        val capture = takeCameraCapture()
        val file = capture?.path?.let(::File)
        val target = capture?.cwd
        if (taken && target != null && file != null) {
            importImage(target, Uri.fromFile(file), file, onImported)
        } else file?.delete()
    }

    @MainThread
    fun requestCamera(targetCwd: String?): String? {
        if (savedState.get<String>("cameraPath") != null) return null
        val capture = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        beginCamera(capture.first.absolutePath, targetCwd)
        return capture.second.toString()
    }

    fun requestImagePicker(targetCwd: String?) {
        beginPicker(targetCwd)
    }

    fun imagePickerLaunchFailed(message: String?) {
        takePickerCwd()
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
        if (discardSession) {
            discard()
            return
        }
        importRequest = null
        importJob?.cancel()
        composer = ChatAttachmentState()
    }

    fun discard() {
        importRequest = null
        importJob?.cancel()
        takeCameraCapture()?.let { File(it.path).delete() }
        takePickerCwd()
        composer = ChatAttachmentState()
    }

    fun beginPicker(targetCwd: String?) {
        savedState["pickerCwd"] = targetCwd
    }

    fun takePickerCwd(): String? = savedState.get<String>("pickerCwd").also {
        savedState["pickerCwd"] = null
    }

    fun beginCamera(path: String, targetCwd: String?) {
        savedState["cameraPath"] = path
        savedState["cameraCwd"] = targetCwd
    }

    fun takeCameraCapture(): CameraCapture? {
        val path = savedState.get<String>("cameraPath")
        val target = savedState.get<String>("cameraCwd")
        savedState["cameraPath"] = null
        savedState["cameraCwd"] = null
        return path?.let { CameraCapture(it, target) }
    }

    fun showAttachmentError(message: String) {
        composer = composer.copy(attachmentError = message)
    }

    private fun importImage(targetCwd: String, uri: Uri, intermediate: File? = null, onImported: (ChatImage) -> Unit) {
        if (!active || targetCwd != cwd) {
            intermediate?.delete()
            return
        }
        importJob?.cancel()
        val request = Any()
        importRequest = request
        composer = composer.copy(importingImage = true, attachmentError = null)
        importJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val image = conversation.flatMap { it.importImage(uri) }.getOrElse { if (importRequest === request) composer = composer.copy(attachmentError = it); return@launch }
                if (active && importRequest === request) onImported(image)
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
