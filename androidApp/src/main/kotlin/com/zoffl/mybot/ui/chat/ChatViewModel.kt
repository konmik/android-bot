package com.zoffl.mybot.ui.chat

import android.net.Uri
import androidx.annotation.MainThread
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.coerceIn
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.chat.CameraCaptures
import com.zoffl.mybot.gateway.speech.AndroidMicrophonePermission
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatDraftPrompt(val text: String = "", val selection: TextRange = TextRange.Zero)

data class ChatDraftState(val prompt: ChatDraftPrompt = ChatDraftPrompt(), val attachments: List<ChatImage> = emptyList())

data class CameraCaptureTarget(val path: String, val uri: Uri)

data class ChatComposerState(
    val prompt: ChatDraftPrompt = ChatDraftPrompt(),
    val attachments: List<ChatImage> = emptyList(),
    val attachmentImportInProgress: Boolean = false,
    val attachmentError: String? = null,
)

data class ChatUiState(
    val cwd: String,
    val routeId: String,
    val draft: ChatDraftState,
    val dependencies: ChatScreenDependencies,
    val queuedOperations: List<QueuedChatOperation> = emptyList(),
    val stopRequestsInFlight: Int = 0,
    val operationError: String? = null,
    val lastChatClearId: String? = null,
    val acceptsAttachmentImports: Boolean = false,
    val activeAttachmentImportId: String? = null,
    val attachmentError: String? = null,
) {
    val contextError: String? get() = dependencies.contextError
    val chat: ChatState get() = dependencies.chat
    val projectName: String? get() = dependencies.projectName
    val routeOrOperationError: String? get() = dependencies.route?.error ?: operationError
    val projectOpeningInProgress: Boolean get() = dependencies.route?.isOpeningProject == true
    val scheduledRunCount: Int get() = dependencies.scheduledRunCount
    val hasActiveAttachmentImport: Boolean get() = activeAttachmentImportId != null
    val composer: ChatComposerState get() = ChatComposerState(
        prompt = draft.prompt,
        attachments = draft.attachments,
        attachmentImportInProgress = hasActiveAttachmentImport,
        attachmentError = attachmentError,
    )
    val canAttachImages: Boolean get() = contextError == null && queuedOperations.isEmpty() &&
        stopRequestsInFlight == 0 && chat.pendingControl == null
    val canDictate: Boolean get() = canUseReadyRoute() && !hasOperation(ChatOperation.Clear) &&
        chat.phase != ChatPhase.Failed && chat.pendingControl != ChatControl.Clear
    val canSubmit: Boolean get() = !hasOperation(ChatOperation.Send) && canSubmitPrompt()
    val canSteer: Boolean get() = !hasOperation(ChatOperation.Steer) && canSteerPrompt()
    val canStop: Boolean get() = stopRequestsInFlight == 0 && canStopConversation()
    val canClear: Boolean get() = !hasOperation(ChatOperation.Clear) && canClearConversation()
}

data class ChatScreenDependencies(
    val chat: ChatState = ChatState(),
    val route: ChatRouteState? = null,
    val projectName: String? = null,
    val contextError: String? = null,
    val isProjectSelected: Boolean = false,
    val setupReady: Boolean,
    val isSessionOpen: Boolean = false,
    val hasPendingPrompt: Boolean = false,
    val scheduledRunCount: Int = 0,
)

enum class ChatOperation { Send, Steer, Clear }

class QueuedChatOperation(val operation: ChatOperation)

private fun ChatUiState.hasOperation(operation: ChatOperation): Boolean = queuedOperations.any { it.operation == operation }

private fun ChatUiState.canUseRoute(): Boolean = dependencies.isProjectSelected && dependencies.route?.isOpeningProject == false

private fun ChatUiState.canUseReadyRoute(): Boolean = canUseRoute() && dependencies.setupReady && dependencies.route?.setupRequired == false

private fun ChatUiState.canEnqueueDraftPrompt(): Boolean = canUseReadyRoute() && dependencies.isSessionOpen && chat.pendingControl == null &&
    !hasActiveAttachmentImport &&
    (draft.prompt.text.isNotBlank() || draft.attachments.isNotEmpty())

private fun ChatUiState.canSubmitPrompt(): Boolean = canEnqueueDraftPrompt() && scheduledRunCount == 0 && !dependencies.hasPendingPrompt &&
    chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Starting, ChatPhase.Ready)

private fun ChatUiState.canSteerPrompt(): Boolean = canEnqueueDraftPrompt() && chat.phase == ChatPhase.Responding && chat.agentBusy

private fun ChatUiState.canControl(): Boolean = dependencies.isSessionOpen && canUseRoute() && chat.pendingControl == null

private fun ChatUiState.canStopConversation(): Boolean = canControl() && chat.phase == ChatPhase.Responding

private fun ChatUiState.canClearConversation(): Boolean = canControl() && chat.phase in setOf(ChatPhase.NotStarted, ChatPhase.Ready) &&
    !chat.agentBusy && !chat.loadingHistory && scheduledRunCount == 0 && !hasActiveAttachmentImport

data class ChatRouteState(
    val cwd: String? = null,
    val isOpeningProject: Boolean = true,
    val setupRequired: Boolean = false,
    val error: String? = null,
    val routeId: String,
)

class ChatRouteViewModel(
    savedState: SavedStateHandle,
    routes: ChatRouteRegistry,
) : ViewModel() {
    private val routeId: String = savedState.get<String>("route-id")
        ?: UUID.randomUUID().toString().also { savedState["route-id"] = it }
    private val route = routes.create(routeId, savedState, viewModelScope)
    val state: StateFlow<ChatRouteState> = route.state

    fun resume() = route.resume()
}

data class ProjectChatLaunch(val cwd: String, val routeId: String)

class ChatViewModel(
    private val savedStateHandle: SavedStateHandle,
    private val projectChats: ProjectChats,
    private val setupReadiness: SetupReadiness,
    private val chatRouteRegistry: ChatRouteRegistry,
    dictationSessions: DictationSessions,
    private val androidMicrophonePermission: AndroidMicrophonePermission,
    private val cameraCaptures: CameraCaptures,
) : ViewModel() {
    private val mutableState = MutableStateFlow(initialState())
    val state: StateFlow<ChatUiState> = mutableState.asStateFlow()
    private val dictationSession = dictationSessions.create()

    init {
        viewModelScope.launch {
            val current = state.value
            val observations = chatContext(current.cwd, current.routeId).map { (session, route) ->
                combine(session.state, projectChats.state, route.state, setupReadiness.state) { sessionState, projectsState, routeState, setup ->
                    screenDependencies(current.cwd, sessionState, projectsState, routeState, setup is SetupReady)
                }
            }.getOrElse { error ->
                setupReadiness.state.map { setup ->
                    ChatScreenDependencies(contextError = error, setupReady = setup is SetupReady)
                }
            }
            observations.collect { observed -> mutableState.update { it.copy(dependencies = observed) } }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            dictationSession.transcripts.collect { transcript ->
                if (canDictateNow()) editPrompt(state.value.draft.prompt.insertDictation(transcript.text))
            }
        }
        viewModelScope.launch {
            state.map { it.canDictate }.distinctUntilChanged().collect(dictationSession::setEnabled)
        }
        viewModelScope.launch {
            val session = projectChats.context(state.value.cwd).getOrElse { return@launch }
            session.state.map { it.chat.rejectedPrompt }.distinctUntilChanged().collect { rejected ->
                val current = mutableState.value.draft
                if (rejected != null && current.prompt.text.isEmpty() && current.attachments.isEmpty()) {
                    val prompt = ChatDraftPrompt(rejected.text, TextRange(rejected.text.length))
                    saveDraft(ChatDraftState(prompt, rejected.images.toList()))
                }
            }
        }
    }

    private fun initialState(): ChatUiState {
        val cwd = checkNotNull(savedStateHandle.get<String>("cwd"))
        val routeId = checkNotNull(savedStateHandle.get<String>("route-id"))
        val setupReady = setupReadiness.state.value is SetupReady
        val dependencies = chatContext(cwd, routeId).map { (session, route) ->
            screenDependencies(cwd, session.state.value, projectChats.state.value, route.state.value, setupReady)
        }.getOrElse { ChatScreenDependencies(contextError = it, setupReady = setupReady) }
        return ChatUiState(
            cwd = cwd,
            routeId = routeId,
            draft = ChatDraftState(
                prompt = ChatDraftPrompt(savedStateHandle["prompt"] ?: "",
                    TextRange(savedStateHandle["selectionStart"] ?: 0, savedStateHandle["selectionEnd"] ?: 0)).withClampedSelection(),
                attachments = savedStateHandle.get<ArrayList<String>>("attachments").orEmpty()
                    .chunked(2).map { ChatImage(it[0], it[1]) },
            ),
            dependencies = dependencies,
        )
    }

    private fun chatContext(cwd: String, routeId: String): Result<Pair<ProjectSession, DefaultChatRoute>, String> =
        projectChats.context(cwd).flatMap { session -> chatRouteRegistry[routeId].map { session to it } }

    private fun screenDependencies(
        cwd: String,
        sessionState: ProjectSessionState,
        projectsState: ProjectChatsState,
        routeState: ChatRouteState,
        setupReady: Boolean,
    ): ChatScreenDependencies = ChatScreenDependencies(
        chat = sessionState.chat,
        route = routeState,
        projectName = projectsState.projects.projects.find { it.cwd == cwd }?.name,
        isProjectSelected = projectsState.chat.cwd == cwd,
        setupReady = setupReady,
        isSessionOpen = sessionState.availability == SessionAvailability.Open,
        hasPendingPrompt = sessionState.pending,
        scheduledRunCount = sessionState.scheduled,
    )

    private fun commandContext(): Result<Pair<ProjectSession, ChatUiState>, String> {
        val current = state.value
        return chatContext(current.cwd, current.routeId).map { (session, route) ->
            session to current.copy(dependencies = screenDependencies(current.cwd, session.state.value,
                projectChats.state.value, route.state.value, setupReadiness.canProceed()))
        }
    }

    suspend fun loadOlder() {
        val (target, current) = commandContext().getOrElse { return }
        if (current.canUseReadyRoute()) target.loadOlder().getOrElse { return }
    }

    fun onImagePicked(uri: Uri) = importImageAttachment(uri)

    fun onCameraResult(path: String, photoTaken: Boolean) {
        val file = File(path)
        if (photoTaken) importImageAttachment(Uri.fromFile(file), file)
        else file.delete()
    }

    @MainThread
    fun prepareCameraCapture(): CameraCaptureTarget? {
        val (file, uri) = cameraCaptures.create().getOrElse {
            showAttachmentError(it)
            return null
        }
        return CameraCaptureTarget(file.absolutePath, uri)
    }

    fun onImagePickerLaunchFailed(message: String?) = showAttachmentError(message ?: "Could not open the image picker.")

    fun onCameraLaunchFailed(path: String, message: String?) {
        File(path).delete()
        showAttachmentError(message ?: "Could not open the camera.")
    }

    fun onChatContentShown() {
        mutableState.update { it.copy(acceptsAttachmentImports = true) }
    }

    fun onChatContentDisposed(discardDraft: Boolean = false, recreatingActivity: Boolean = false) {
        if (recreatingActivity && !discardDraft) return
        mutableState.update { it.copy(acceptsAttachmentImports = false, activeAttachmentImportId = null, attachmentError = null) }
        if (discardDraft) saveDraft(ChatDraftState())
        dictationSession.cancel()
    }

    private fun showAttachmentError(message: String) {
        mutableState.update { it.copy(attachmentError = message) }
    }

    private fun importImageAttachment(uri: Uri, temporaryCameraFile: File? = null) {
        val current = state.value
        if (!current.acceptsAttachmentImports) {
            temporaryCameraFile?.delete()
            return
        }
        val importId = UUID.randomUUID().toString()
        mutableState.update { it.copy(activeAttachmentImportId = importId, attachmentError = null) }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                coroutineScope {
                    val cancelWhenImportChanges = launch(start = CoroutineStart.UNDISPATCHED) {
                        state.first { it.activeAttachmentImportId != importId }
                        this@coroutineScope.cancel()
                    }
                    try {
                        ensureActive()
                        val result = projectChats.context(current.cwd).flatMap { it.importImage(uri) }
                        ensureActive()
                        if (state.value.activeAttachmentImportId == importId) {
                            when (result) {
                                is Result.Success -> addAttachment(result.value)
                                is Result.Failure -> showAttachmentError(result.error)
                            }
                        }
                    } finally {
                        cancelWhenImportChanges.cancel()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (state.value.activeAttachmentImportId == importId) {
                    showAttachmentError(failure.message ?: "Could not attach the image.")
                }
            } finally {
                temporaryCameraFile?.delete()
                mutableState.update { if (it.activeAttachmentImportId == importId) it.copy(activeAttachmentImportId = null) else it }
            }
        }
    }

    fun editPrompt(prompt: ChatDraftPrompt) = saveDraft(mutableState.value.draft.copy(prompt = prompt.withClampedSelection()))

    fun removeAttachment(image: ChatImage) {
        val current = mutableState.value.draft
        saveDraft(current.copy(attachments = current.attachments.filterNot { it.path == image.path }))
    }

    private fun addAttachment(image: ChatImage) {
        val current = mutableState.value.draft
        saveDraft(current.copy(attachments = current.attachments + image))
    }

    private fun saveDraft(next: ChatDraftState) {
        if (mutableState.value.draft == next) return
        savedStateHandle["prompt"] = next.prompt.text
        savedStateHandle["selectionStart"] = next.prompt.selection.start
        savedStateHandle["selectionEnd"] = next.prompt.selection.end
        savedStateHandle["attachments"] = ArrayList(next.attachments.flatMap { listOf(it.path, it.mimeType) })
        mutableState.update { it.copy(draft = next) }
    }

    private fun clearDraftIfCurrent(snapshot: ChatDraftState) {
        if (mutableState.value.draft === snapshot) saveDraft(ChatDraftState())
    }

    private fun canDictateNow(): Boolean = commandContext().map { it.second.canDictate }.getOrElse { false }

    private fun isDictating(): Boolean = dictationSession.state.value.recognitionInProgress

    suspend fun observeDictation(onChanged: (DictationState) -> Unit) {
        dictationSession.state.collect { onChanged(it) }
    }

    fun toggleDictation() {
        val enabled = canDictateNow()
        dictationSession.setEnabled(enabled)
        if (!enabled) return
        dictationSession.toggle(androidMicrophonePermission.granted())
    }

    fun setDictationResumed(resumed: Boolean) {
        dictationSession.setEnabled(canDictateNow())
        dictationSession.setResumed(resumed)
    }

    fun canSubmitNow(): Boolean = !isDictating() && commandContext().map { it.second.canSubmit }.getOrElse { false }

    suspend fun submit(): Boolean {
        val submitted = mutableState.value.draft
        return runQueuedOperation(ChatOperation.Send) {
            val (target, current) = commandContext().getOrElse { return@runQueuedOperation false }
            if (current.draft !== submitted || !current.canSubmitPrompt() || isDictating()) return@runQueuedOperation false
            mutableState.update { it.copy(operationError = null) }
            enqueueDraftPrompt(target, submitted, ProjectSession::send)
        }
    }

    suspend fun steer(): Boolean {
        val submitted = mutableState.value.draft
        return runQueuedOperation(ChatOperation.Steer) {
            val (target, current) = commandContext().getOrElse { return@runQueuedOperation false }
            if (current.draft !== submitted || !current.canSteerPrompt() || isDictating()) return@runQueuedOperation false
            mutableState.update { it.copy(operationError = null) }
            enqueueDraftPrompt(target, submitted, ProjectSession::steer)
        }
    }

    private suspend fun <T> runQueuedOperation(operation: ChatOperation, run: suspend () -> T): T {
        val queued = QueuedChatOperation(operation)
        mutableState.update { it.copy(queuedOperations = it.queuedOperations + queued) }
        try {
            state.first { it.queuedOperations.firstOrNull() === queued }
            return run()
        } finally {
            mutableState.update { it.copy(queuedOperations = it.queuedOperations - queued) }
        }
    }

    private suspend fun enqueueDraftPrompt(
        target: ProjectSession,
        submitted: ChatDraftState,
        enqueue: suspend (ProjectSession, ChatPrompt) -> Result<Unit, String>,
    ): Boolean {
        val prompt = ChatPrompt(submitted.prompt.text, submitted.attachments)
        val previousRejection = target.state.value.chat.rejectedPrompt
        if (!recordResult(enqueue(target, prompt))) return false
        val rejection = target.state.value.chat.rejectedPrompt
        if (rejection === previousRejection || rejection != prompt) clearDraftIfCurrent(submitted)
        return true
    }

    private fun recordResult(result: Result<Unit, String>): Boolean = when (result) {
        is Result.Success -> true
        is Result.Failure -> {
            mutableState.update { it.copy(operationError = result.error) }
            false
        }
    }

    fun stop() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val (target, current) = commandContext().getOrElse { return@launch }
            if (!current.canStopConversation()) return@launch
            mutableState.update { it.copy(stopRequestsInFlight = it.stopRequestsInFlight + 1, operationError = null) }
            try {
                recordResult(target.control(ChatControl.Stop))
            } finally {
                mutableState.update { it.copy(stopRequestsInFlight = it.stopRequestsInFlight - 1) }
            }
        }
    }

    fun clearChat() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (isDictating()) return@launch
            val original = mutableState.value.draft
            runQueuedOperation(ChatOperation.Clear) {
                val (target, current) = commandContext().getOrElse { return@runQueuedOperation }
                if (!current.canClearConversation() || isDictating()) return@runQueuedOperation
                mutableState.update { it.copy(operationError = null) }
                if (!recordResult(target.control(ChatControl.Clear))) return@runQueuedOperation
                val clearId = UUID.randomUUID().toString()
                mutableState.update { it.copy(lastChatClearId = clearId, activeAttachmentImportId = null, attachmentError = null) }
                dictationSession.cancel()
                clearDraftIfCurrent(original)
            }
        }
    }

    override fun onCleared() {
        dictationSession.cancel()
        mutableState.update { it.copy(acceptsAttachmentImports = false, activeAttachmentImportId = null) }
    }
}

private fun ChatDraftPrompt.withClampedSelection() = copy(selection = selection.coerceIn(0, text.length))

fun ChatDraftPrompt.insertDictation(transcript: String): ChatDraftPrompt {
    val before = text.substring(0, selection.min)
    val after = text.substring(selection.max)
    fun needsSpace(left: Char?, right: Char?): Boolean = left != null && right != null &&
        !left.isWhitespace() && !right.isWhitespace() && left !in "([{" && right !in ".,!?;:)]}"
    val leading = if (needsSpace(before.lastOrNull(), transcript.firstOrNull())) " " else ""
    val trailing = if (needsSpace(transcript.lastOrNull(), after.firstOrNull())) " " else ""
    return ChatDraftPrompt(
        text = before + leading + transcript + trailing + after,
        selection = TextRange(before.length + leading.length + transcript.length),
    )
}
