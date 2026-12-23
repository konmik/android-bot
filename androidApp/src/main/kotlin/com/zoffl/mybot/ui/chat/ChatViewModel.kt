package com.zoffl.mybot.ui.chat

import android.net.Uri
import android.view.Surface
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.PreparedCameraCapture
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatAttachmentStore
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class ChatViewModel(
    savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val dictation: Dictation,
    private val attachments: ChatAttachmentStore,
    private val virtualScreenPreview: VirtualScreenPreview,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    private val cwd: String = projectFolder?.let { "/projects/$it" } ?: OPEN_CHAT_CWD
    private val ownerId: String = UUID.randomUUID().toString()
    private val stateful: Stateful<ChatUiState> = stateful(
        scope = viewModelScope,
        initial = buildChatUiState(
            cwd,
            if (isActiveSessionLoaded(cwd, projectFolder, projectChats.state.value)) ChatOpenPhase.Ready else ChatOpenPhase.Opening,
            ChatSources(
                projects = projectChats.state.value,
                dictation = dictation.state.value,
                virtualScreenPreview = virtualScreenPreview.state.value,
            ),
            ownerId,
        ),
        reduce = { sources -> buildChatUiState(cwd, openPhaseOf(this), sources, ownerId) },
        combined = combine(projectChats.state, dictation.state, virtualScreenPreview.state, ::ChatSources),
    )
    val state: StateFlow<ChatUiState> = stateful.state

    val rejectedPrompts: Flow<ChatPrompt> = projectChats.rejectedPrompts.filter { it.first == cwd }.map { it.second }

    init {
        viewModelScope.launch { openChat() }
        viewModelScope.launch {
            projectChats.state.collect { projects ->
                if (!isChatDictationRouteEligible(cwd, projects)) {
                    dictation.cancel(ownerId)
                }
            }
        }
    }

    private fun publishOpenPhase(phase: ChatOpenPhase) {
        if (phase is ChatOpenPhase.Failed) dictation.cancel(ownerId)
        val sources = ChatSources(
            projects = projectChats.state.value,
            dictation = dictation.state.value,
            virtualScreenPreview = virtualScreenPreview.state.value,
        )
        stateful.update { buildChatUiState(cwd, phase, sources, ownerId) }
    }

    private suspend fun openChat() {
        try {
            projectChats.select(projectFolder).getOrElse { error ->
                currentCoroutineContext().ensureActive()
                publishOpenPhase(ChatOpenPhase.Failed(UiText.Literal(error)))
                return
            }
            currentCoroutineContext().ensureActive()
            publishOpenPhase(ChatOpenPhase.Ready)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val fallbackError = if (projectFolder == null) R.string.chat_error_open_chat else R.string.chat_error_open_project
            publishOpenPhase(ChatOpenPhase.Failed(error.message?.let(UiText::Literal) ?: UiText.Resource(fallbackError)))
        }
    }

    suspend fun loadOlder(): Result<Unit, String> = projectChats.loadOlder(cwd)

    suspend fun send(prompt: ChatPrompt): Result<Unit, UiText> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure(UiText.Resource(R.string.chat_error_empty_input))
        return projectChats.send(cwd, prompt).fold(
            onSuccess = { Result.Success(it) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, UiText> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure(UiText.Resource(R.string.chat_error_empty_input))
        return projectChats.steer(cwd, prompt).fold(
            onSuccess = { Result.Success(it) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }

    suspend fun stop(): Result<Unit, String> = projectChats.stop(cwd)

    suspend fun clearChat(): Result<Unit, String> {
        val result = projectChats.clear(cwd)
        if (result is Result.Success) dictation.cancel(ownerId)
        return result
    }

    suspend fun createCameraCapture(): Result<PreparedCameraCapture, String> = attachments.createCameraCapture()

    suspend fun importAttachment(uri: Uri): Result<ChatImage, String> = attachments.importAttachment(cwd, uri)

    suspend fun importCameraCapture(id: String): Result<ChatImage, String> = attachments.importCameraCapture(cwd, id)

    fun toggleDictation() {
        val current = state.value as? ChatUiState.Conversation ?: return
        if (!current.composer.dictationEnabled) return
        viewModelScope.launch { dictation.toggle(ownerId) }
    }

    fun consumeDictation(id: String): Boolean = dictation.consumeTranscript(id, ownerId)

    fun cancelDictation() {
        dictation.cancel(ownerId)
    }

    fun toggleVirtualScreenPreview() {
        virtualScreenPreview.toggle()
    }

    fun attachVirtualScreenSurface(surface: Surface) {
        virtualScreenPreview.attachSurface(surface)
    }

    fun detachVirtualScreenSurface(surface: Surface) {
        virtualScreenPreview.detachSurface(surface)
    }

    override fun onCleared() {
        dictation.cancel(ownerId)
        virtualScreenPreview.hide()
    }
}
