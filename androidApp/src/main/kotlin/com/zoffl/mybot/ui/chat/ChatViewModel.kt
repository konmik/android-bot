package com.zoffl.mybot.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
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
)

internal data class CameraCapture(val path: String, val sessionId: String?)

internal class ChatViewModel(
    private val savedState: SavedStateHandle,
    private val sessionId: String?,
) : ViewModel() {
    var composer by mutableStateOf(ChatComposerState(
        prompt = TextFieldValue(savedState["prompt"] ?: "",
            TextRange(savedState["selectionStart"] ?: 0, savedState["selectionEnd"] ?: 0)),
        attachments = savedState.get<ArrayList<String>>("attachments").orEmpty()
            .chunked(2).map { ChatImage(it[0], it[1]) },
    ))
        private set

    private var active = false
    private var importJob: Job? = null
    private var importRequest: Any? = null

    fun enter() {
        active = true
    }

    fun leave(discardSession: Boolean = false) {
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
            dictating = false, dictationError = null)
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

    fun canSubmit(state: ChatState, changingProject: Boolean): Boolean =
        !changingProject && !composer.importingImage && !composer.dictating &&
            state.phase == ChatPhase.Ready && !state.selectingModel &&
            (composer.prompt.text.isNotBlank() || composer.attachments.isNotEmpty())

    fun submit(state: ChatState, changingProject: Boolean, send: (String) -> Unit, sendImages: SendChatImages?): Boolean {
        if (!canSubmit(state, changingProject)) return false
        val sent = sendImages?.invoke(composer.prompt.text, composer.attachments)
            ?: run { send(composer.prompt.text); true }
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
