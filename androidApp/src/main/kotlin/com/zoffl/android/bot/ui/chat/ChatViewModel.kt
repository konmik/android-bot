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
import com.zoffl.android.bot.gateway.links.AndroidLinkLauncher
import com.zoffl.android.bot.gateway.links.LinkOpenError
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.stateful.chat.ChatAttachmentStore
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.projects.OPEN_CHAT_CWD
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private val linkLauncher: AndroidLinkLauncher,
    private val analytics: AppAnalytics,
    private val crashReporter: CrashReporter,
) : ViewModel() {
    private val projectFolder = savedStateHandle.get<String>("project-folder")
    private val cwd: String = projectFolder?.let { "/projects/$it" } ?: OPEN_CHAT_CWD
    private val ownerId: String = UUID.randomUUID().toString()
    private val openChatLock = Mutex()
    private val stateLock = Any()
    private var snapshot = ChatInternals(
        openPhase = if (isActiveSessionLoaded(cwd, projectFolder, projectChats.state.value)) ChatOpenPhase.Ready else ChatOpenPhase.Opening,
        sources = ChatSources(
            projects = projectChats.state.value,
            dictation = dictation.state.value,
            virtualScreenPreview = virtualScreenPreview.state.value,
        ),
    )
    private val mutableState = MutableStateFlow(
        buildChatUiState(cwd, snapshot.openPhase, snapshot.sources, ownerId, snapshot.rejectedPrompt),
    )
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()

    init {
        projectChats.setChatOpen(cwd, ownerId, true)
        viewModelScope.launch {
            combine(projectChats.state, dictation.state, virtualScreenPreview.state, ::ChatSources).collect { sources ->
                getAndUpdateSnapshot { it.copy(sources = sources) }
            }
        }
        viewModelScope.launch {
            projectChats.rejectedPrompts.filter { it.first == cwd }.collect { [_, prompt] ->
                val rejected = RejectedChatPrompt(UUID.randomUUID().toString(), prompt)
                getAndUpdateSnapshot { it.copy(rejectedPrompt = rejected) }
            }
        }
        viewModelScope.launch { openChat() }
        viewModelScope.launch { observeProjectEffects() }
    }

    private fun getAndUpdateSnapshot(transform: (ChatInternals) -> ChatInternals): ChatInternals = synchronized(stateLock) {
        val previous = snapshot
        val next = transform(previous)
        if (next != previous) {
            snapshot = next
            mutableState.value = buildChatUiState(cwd, next.openPhase, next.sources, ownerId, next.rejectedPrompt)
        }
        previous
    }

    private fun isOpenReady(): Boolean = synchronized(stateLock) {
        snapshot.openPhase is ChatOpenPhase.Ready
    }

    private fun isOpenSession(session: ProjectSessionState): Boolean =
        session.availability == SessionAvailability.Open

    private fun isUnloadedOpenSession(session: ProjectSessionState): Boolean =
        (!session.loaded) and isOpenSession(session)

    private fun isUnloadedActiveOpenSession(session: ProjectSessionState): Boolean =
        session.activeViewer and isUnloadedOpenSession(session)

    private fun needsSessionReopen(projects: ProjectChatsState): Boolean {
        val session = projects.sessions[cwd] ?: return false
        return isUnloadedActiveOpenSession(session)
    }

    private suspend fun observeProjectEffects() {
        var wasReopenNeeded = false
        projectChats.state.collect { projects ->
            wasReopenNeeded = handleProjectEffect(projects, wasReopenNeeded)
        }
    }

    private fun handleProjectEffect(projects: ProjectChatsState, wasReopenNeeded: Boolean): Boolean {
        cancelDictationIfIneligible(projects)
        val reopenNeeded = needsSessionReopen(projects)
        if (shouldLaunchSessionReopen(reopenNeeded, wasReopenNeeded)) {
            viewModelScope.launch { openChat(onlyIfNeedsReopen = true) }
        }
        return reopenNeeded
    }

    private fun cancelDictationIfIneligible(projects: ProjectChatsState) {
        if (!isChatDictationRouteEligible(cwd, projects)) dictation.cancel(ownerId)
    }

    private fun shouldLaunchSessionReopen(reopenNeeded: Boolean, wasReopenNeeded: Boolean): Boolean =
        reopenNeeded and canTriggerSessionReopen(wasReopenNeeded)

    private fun canTriggerSessionReopen(wasReopenNeeded: Boolean): Boolean =
        (!wasReopenNeeded) and isOpenReady()

    private fun publishOpenPhase(phase: ChatOpenPhase) {
        if (phase is ChatOpenPhase.Failed) dictation.cancel(ownerId)
        getAndUpdateSnapshot { it.copy(openPhase = phase) }
    }

    private suspend fun openChat(onlyIfNeedsReopen: Boolean = false) {
        openChatLock.withLock {
            if (shouldRunOpenChat(onlyIfNeedsReopen)) executeOpenChat()
        }
    }

    private fun shouldRunOpenChat(onlyIfNeedsReopen: Boolean): Boolean =
        (!onlyIfNeedsReopen) or isReopenReady()

    private fun isReopenReady(): Boolean =
        isOpenReady() and needsSessionReopen(projectChats.state.value)

    private suspend fun executeOpenChat() {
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
        val previous = getAndUpdateSnapshot { current ->
            if (current.rejectedPrompt?.id == id) current.copy(rejectedPrompt = null) else current
        }
        return previous.rejectedPrompt?.id == id
    }

    suspend fun loadOlder(): Result<Unit, String> = projectChats.loadOlder(cwd)

    suspend fun send(prompt: ChatPrompt): Result<Unit, UiText> = submitPrompt(prompt, projectChats::send).also {
        if (it is Result.Success) analytics.log(CoreAppEvent.ChatMessageSent(cwd, prompt.images.isNotEmpty())).handleFailure { error -> log { error } }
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
        if (consumed) viewModelScope.launch { analytics.log(CoreAppEvent.VoiceDictationCompleted).handleFailure { log { it } } }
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

    suspend fun openLink(url: String): Result<Unit, UiText> = linkLauncher.openLink(url).fold(
        onSuccess = { Result.Success(it) },
        onFailure = { Result.Failure(linkErrorText(it)) },
    )

    private fun linkErrorText(error: LinkOpenError): UiText = when (error) {
        LinkOpenError.BrowserUnavailable -> UiText.Resource(R.string.chat_error_open_browser)
        LinkOpenError.AppUnavailable -> UiText.Resource(R.string.chat_error_open_link)
    }

    fun reportAiContent(reason: AiReportReason) {
        viewModelScope.launch { analytics.log(CoreAppEvent.AiContentReported(reason)).handleFailure { log { it } } }
    }

    override fun onCleared() {
        projectChats.setChatOpen(cwd, ownerId, false)
        dictation.cancel(ownerId)
        virtualScreenPreview.hide()
    }
}
