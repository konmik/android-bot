package com.zoffl.android.bot.ui.chat

import android.net.Uri
import android.view.Surface
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.analytics.AiReportReason
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.CoreAppEvent
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.crashlytics.CrashSource
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.chat.PreparedCameraCapture
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.chat.ChatAttachmentStore
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private data class ChatInternals(
    val openPhase: ChatOpenPhase,
    val sources: ChatSources,
    val rejectedPrompt: RejectedChatPrompt? = null,
)

class ChatViewModel(
    savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val dictation: Dictation,
    private val attachments: ChatAttachmentStore,
    private val virtualScreenPreview: VirtualScreenPreview,
    private val analytics: AppAnalytics,
    private val crashReporter: CrashReporter,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    private val cwd: String = projectFolder?.let { "/projects/$it" } ?: OPEN_CHAT_CWD
    private val ownerId: String = UUID.randomUUID().toString()
    private val internals = MutableStateFlow(
        ChatInternals(
            openPhase = if (isActiveSessionLoaded(cwd, projectFolder, projectChats.state.value)) ChatOpenPhase.Ready else ChatOpenPhase.Opening,
            sources = ChatSources(
                projects = projectChats.state.value,
                dictation = dictation.state.value,
                virtualScreenPreview = virtualScreenPreview.state.value,
            ),
        ),
    )
    val state: StateFlow<ChatUiState> = internals
        .map { buildChatUiState(cwd, it.openPhase, it.sources, ownerId, it.rejectedPrompt) }
        .distinctUntilChanged()
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            buildChatUiState(cwd, internals.value.openPhase, internals.value.sources, ownerId, internals.value.rejectedPrompt),
        )

    init {
        projectChats.setChatOpen(cwd, ownerId, true)
        viewModelScope.launch {
            combine(projectChats.state, dictation.state, virtualScreenPreview.state, ::ChatSources).collect { sources ->
                internals.update { it.copy(sources = sources) }
            }
        }
        viewModelScope.launch {
            projectChats.rejectedPrompts.filter { it.first == cwd }.collect { [_, prompt] ->
                val rejected = RejectedChatPrompt(UUID.randomUUID().toString(), prompt)
                internals.update { it.copy(rejectedPrompt = rejected) }
            }
        }
        viewModelScope.launch { openChat() }
        viewModelScope.launch {
            projectChats.state
                .map { projects ->
                    val session = projects.sessions[cwd]
                    session != null && session.activeViewer && !session.loaded && session.availability == SessionAvailability.Open
                }
                .distinctUntilChanged()
                .filter { it }
                .collect {
                    if (internals.value.openPhase is ChatOpenPhase.Ready) openChat()
                }
        }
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
        internals.update { it.copy(openPhase = phase) }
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
            crashReporter.record(CrashSource.ChatOpen, error).handleFailure { log { it } }
        }
    }

    fun consumeRejectedPrompt(id: String): Boolean {
        val previous = internals.getAndUpdate { current ->
            if (current.rejectedPrompt?.id == id) current.copy(rejectedPrompt = null) else current
        }
        return previous.rejectedPrompt?.id == id
    }

    suspend fun loadOlder(): Result<Unit, String> = projectChats.loadOlder(cwd)

    suspend fun send(prompt: ChatPrompt): Result<Unit, UiText> = submitPrompt(prompt, projectChats::send).also {
        if (it is Result.Success) analytics.log(CoreAppEvent.ChatMessageSent(cwd, prompt.images.isNotEmpty()))
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, UiText> = submitPrompt(prompt, projectChats::steer)

    private suspend fun submitPrompt(
        prompt: ChatPrompt,
        dispatch: suspend (String, ChatPrompt) -> Result<Unit, String>,
    ): Result<Unit, UiText> {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return Result.Failure(UiText.Resource(R.string.chat_error_empty_input))
        return dispatch(cwd, prompt).fold(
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

    suspend fun toggleDictation() {
        dictation.toggle(ownerId)
    }

    fun consumeDictation(id: String): Boolean = dictation.consumeTranscript(id, ownerId).also { consumed ->
        if (consumed) analytics.log(CoreAppEvent.VoiceDictationCompleted)
    }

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

    fun reportAiContent(reason: AiReportReason) {
        analytics.log(CoreAppEvent.AiContentReported(reason))
    }

    override fun onCleared() {
        projectChats.setChatOpen(cwd, ownerId, false)
        dictation.cancel(ownerId)
        virtualScreenPreview.hide()
    }
}
