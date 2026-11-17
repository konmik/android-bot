package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationState
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ConversationLifecycleState(
    val chat: ChatState,
    val activity: ChatPhase? = null,
    val pending: Boolean = false,
)

private data class ConversationLocalState(
    val retained: ChatState,
    val pendingPrompt: ChatPrompt? = null,
    val pendingHistory: Boolean = false,
    val failure: String? = null,
    val rejectedPrompt: ChatPrompt? = null,
)

private fun conversationLifecycleState(local: ConversationLocalState, conversation: ConversationState?): ConversationLifecycleState {
    val native = conversation?.chat
    val source = when {
        native == null -> local.retained
        native.phase == ChatPhase.Starting -> local.retained.copy(phase = ChatPhase.Starting, error = null,
            agentBusy = false, requiresDeviceControlAccess = native.requiresDeviceControlAccess)
        else -> native.copy(sessionId = local.retained.sessionId)
    }
    val chat = when {
        local.failure != null -> source.copy(phase = ChatPhase.Failed, error = local.failure)
        else -> source
    }.let { if (local.rejectedPrompt == null) it else it.copy(rejectedPrompt = local.rejectedPrompt) }
    val activity = native?.let {
        if (it.agentBusy || it.loadingHistory || it.phase == ChatPhase.Responding) ChatPhase.Responding else it.phase
    }
    val pending = local.pendingPrompt?.takeIf { conversation?.terminal != true && conversation?.lastSubmittedPromptId == null }
    val displayed = if (pending == null) chat else chat.copy(messages = chat.messages + ChatMessage(ChatRole.User, buildList {
        if (pending.text.isNotBlank()) add(ChatContent.Text(pending.text))
        addAll(pending.images.map { ChatContent.Image(it) })
    }, id = "pending:startup"))
    return ConversationLifecycleState(displayed, activity, local.pendingPrompt != null || local.pendingHistory)
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationLifecycle(
    private val location: SessionLocation,
    private val createSession: ConversationSessionFactory,
    private val access: SessionAccess,
    dispatcher: CoroutineDispatcher,
) {
    private data class Loaded(val session: ConversationSession, val origin: ConversationOrigin, val observer: Job? = null, val closing: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val local = MutableStateFlow(ConversationLocalState(ChatState(phase = ChatPhase.NotStarted, sessionId = location.id)))
    private val resource = MutableStateFlow<Loaded?>(null)
    private val native = resource.flatMapLatest { it?.takeUnless { loaded -> loaded.closing }?.session?.state ?: flowOf(null) }.distinctUntilChanged()
    val state: StateFlow<ConversationLifecycleState> = combine(local, native, ::conversationLifecycleState)
        .stateIn(scope, SharingStarted.Eagerly, conversationLifecycleState(local.value, null))

    private fun currentState() = conversationLifecycleState(local.value, resource.value?.takeUnless { it.closing }?.session?.state?.value)

    suspend fun awaitPublished() {
        combine(state, local, native, access.state) { published, _, _, admission ->
            admission.availability == SessionAvailability.Retired || published == currentState()
        }.first { it }
    }

    private fun unloadResource(): ConversationSession? {
        val previous = resource.value
        if (previous?.closing == true) return previous.session
        val displayed = currentState().chat
        val queued = local.value.pendingPrompt
        local.value = local.value.copy(retained = displayed.copy(pendingControl = null,
            phase = if (displayed.phase == ChatPhase.Starting || displayed.phase == ChatPhase.Responding) ChatPhase.Ready else displayed.phase,
            agentBusy = false, activity = PiActivity.Idle, requiresDeviceControlAccess = false,
            messages = displayed.messages.filterNot { it.id == "pending:startup" }, rejectedPrompt = queued ?: displayed.rejectedPrompt),
            pendingPrompt = null, pendingHistory = false, failure = null, rejectedPrompt = null)
        resource.value = previous?.copy(closing = true)
        previous?.observer?.cancel()
        previous?.session?.close()
        if (previous != null) scope.launch {
            val closed = previous.session.awaitClosed(location.id)
            access.update {
                if (resource.value?.session !== previous.session || resource.value?.closing != true) return@update
                resource.value = null
                if (closed is Result.Failure) local.value = local.value.copy(failure = closed.error)
            }
        }
        return previous?.session
    }

    private suspend fun ensureLoaded(origin: ConversationOrigin = location.origin): Result<ConversationSession, String> {
        resource.value?.takeUnless { it.closing }?.let {
            if (it.session.state.value.chat.phase != ChatPhase.Failed &&
                (origin != ConversationOrigin.Scheduled || it.origin.displayPolicy == origin.displayPolicy)) return Result.Success(it.session)
        }
        unloadResource()?.awaitClosed(location.id)?.getOrElse { return Result.Failure(it) }
        resource.value = null
        local.value = local.value.copy(retained = currentState().chat.copy(phase = ChatPhase.Starting, error = null, agentBusy = false), failure = null, rejectedPrompt = null)
        val opened = createSession(location.copy(origin = origin))
        val loaded = Loaded(opened, origin)
        resource.value = loaded
        val observer = scope.launch {
            opened.state.map { it.chat }.distinctUntilChanged().collect { observed ->
                access.update {
                    if (resource.value?.session !== opened || resource.value?.closing == true) return@update
                    local.value = local.value.copy(failure = null, rejectedPrompt = null)
                    if (observed.phase == ChatPhase.Ready) {
                        local.value.pendingPrompt?.let { prompt ->
                            if (opened.send(prompt.text, prompt.images)) local.value = local.value.copy(pendingPrompt = null)
                        }
                        if (local.value.pendingHistory) {
                            local.value = local.value.copy(pendingHistory = false)
                            opened.loadOlder()
                        }
                    } else if (observed.phase == ChatPhase.Failed) {
                        local.value = local.value.copy(rejectedPrompt = local.value.pendingPrompt ?: local.value.rejectedPrompt,
                            pendingPrompt = null, pendingHistory = false)
                    }
                }
            }
        }
        resource.value = loaded.copy(observer = observer)
        return Result.Success(opened)
    }

    suspend fun open(): Result<ConversationSession, String> = access.open { ensureLoaded() }

    suspend fun openScheduled(): Result<ConversationSession, String> = access.open { ensureLoaded(ConversationOrigin.Scheduled) }

    suspend fun awaitIdle() {
        combine(state, local, native) { _, _, _ ->
            val current = currentState()
            !current.pending && current.activity != ChatPhase.Starting && current.activity != ChatPhase.Responding &&
                !current.chat.agentBusy && !current.chat.loadingHistory && current.chat.pendingControl == null
        }.first { it }
    }

    suspend fun fail(message: String) = access.update {
        local.value = local.value.copy(failure = message)
    }

    suspend fun reportCloseFailure(closing: ConversationSession, message: String) = access.update {
        if (resource.value?.session === closing) local.value = local.value.copy(failure = message)
    }

    suspend fun send(prompt: String, images: List<ChatImage>): Boolean = access.send {
        if ((prompt.isBlank() && images.isEmpty()) || local.value.pendingPrompt != null) return@send false
        val opened = ensureLoaded().getOrElse { message -> local.value = local.value.copy(failure = message); return@send false }
        when (opened.state.value.chat.phase) {
            ChatPhase.Starting -> local.value = local.value.copy(pendingPrompt = ChatPrompt(prompt, images.toList()))
            ChatPhase.Ready -> if (!opened.send(prompt, images)) return@send false
            else -> return@send false
        }
        true
    }

    suspend fun loadOlder() = access.loadHistory {
        val opened = ensureLoaded().getOrElse { message -> local.value = local.value.copy(failure = message); return@loadHistory }
        if (opened.state.value.chat.phase == ChatPhase.Starting) local.value = local.value.copy(pendingHistory = true)
        else opened.loadOlder()
    }

    suspend fun steer(prompt: String, images: List<ChatImage>): Boolean = access.steer {
        resource.value?.takeUnless { it.closing }?.session?.steer(prompt, images) ?: false
    }

    suspend fun control(action: ChatControl): Boolean {
        if (action == ChatControl.Clear) {
            val opened = open().getOrElse { return false }
            opened.state.first { it.terminal || it.chat.phase != ChatPhase.Starting }
        }
        return access.control(action) {
            resource.value?.takeUnless { it.closing }?.session?.control(action) ?: false
        }
    }

    suspend fun clearScheduled(opened: ConversationSession): Result<Boolean, String> = access.open {
        if (resource.value?.takeUnless { it.closing }?.session !== opened) return@open Result.Failure("The session is unavailable.")
        val current = opened.state.value.chat
        if (local.value.pendingPrompt != null || current.phase != ChatPhase.Ready || current.agentBusy ||
            current.loadingHistory || current.pendingControl != null) return@open Result.Success(false)
        if (!opened.control(ChatControl.Clear)) return@open Result.Failure(opened.state.value.chat.error ?: "Could not clear the chat.")
        Result.Success(true)
    }

    suspend fun submitScheduled(opened: ConversationSession, prompt: String, dispatch: PromptDispatch): Result<Boolean, String> = access.open {
        if (resource.value?.takeUnless { it.closing }?.session !== opened) return@open Result.Failure("The session is unavailable.")
        val current = opened.state.value.chat
        if (local.value.pendingPrompt != null || current.phase != ChatPhase.Ready || current.loadingHistory) return@open Result.Success(false)
        if (!opened.dispatchPrompt(location.id, prompt, dispatch).getOrElse { return@open Result.Failure(it) }) return@open Result.Success(false)
        Result.Success(true)
    }

    suspend fun finishScheduled(opened: ConversationSession?): ConversationSession? = access.inspect {
        if (opened != null && resource.value?.takeUnless { it.closing }?.session === opened) unloadResource() else null
    }

    suspend fun model() = access.inspect { currentState().chat.model }

    suspend fun prepareBackup(): Boolean = access.prepareBackup {
        if (resource.value?.closing == true) return@prepareBackup false
        val current = resource.value?.session?.state?.value?.chat
        local.value.pendingPrompt == null && !local.value.pendingHistory &&
            current?.phase != ChatPhase.Starting && current?.phase != ChatPhase.Responding && current?.loadingHistory != true && current?.pendingControl == null
    }

    suspend fun unload(): Result<Unit, String> {
        val closing = access.unload { unloadResource() }
        closing?.awaitClosed(location.id)?.getOrElse { return Result.Failure(it) }
        awaitPublished()
        return Result.Success(Unit)
    }

    suspend fun unloadForDeletion(): ConversationSession? = access.unload { unloadResource() }

    suspend fun retire() = access.retire {
        unloadResource()
        scope.cancel()
    }
}
