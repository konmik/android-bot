package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.flatMap
import android.net.Uri
import androidx.annotation.MainThread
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

data class CameraCapture(val path: String, val uri: Uri)

class ChatAttachmentSession(
    private val scope: CoroutineScope,
    private val conversation: Result<ProjectSession, String>,
    private val cameraCaptures: CameraCaptures,
) {
    private val mutableState = MutableStateFlow(ChatAttachmentState())
    val state = mutableState.asStateFlow()
    private var composer: ChatAttachmentState
        get() = mutableState.value
        set(value) { mutableState.value = value }

    fun pickedImage(uri: Uri, onImported: (ChatImage) -> Unit) {
        importImage(uri, onImported = onImported)
    }

    fun cameraResult(path: String, taken: Boolean, onImported: (ChatImage) -> Unit) {
        val file = File(path)
        if (taken) importImage(Uri.fromFile(file), file, onImported)
        else file.delete()
    }

    @MainThread
    fun requestCamera(): CameraCapture? {
        val (file, uri) = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        return CameraCapture(file.absolutePath, uri)
    }

    fun imagePickerLaunchFailed(message: String?) {
        showAttachmentError(message ?: "Could not open the image picker.")
    }

    fun cameraLaunchFailed(path: String, message: String?) {
        File(path).delete()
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
        discard()
    }

    fun discard() {
        importRequest = null
        importJob?.cancel()
        composer = ChatAttachmentState()
    }

    private fun showAttachmentError(message: String) {
        composer = composer.copy(attachmentError = message)
    }

    private fun importImage(uri: Uri, intermediate: File? = null, onImported: (ChatImage) -> Unit) {
        if (!active) {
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
    }
}
