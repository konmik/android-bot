package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSession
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

private fun conversationLifecycleState(local: ConversationLocalState, native: ChatState?): ConversationLifecycleState {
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
    return ConversationLifecycleState(chat, activity, local.pendingPrompt != null || local.pendingHistory)
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationLifecycle(
    private val location: SessionLocation,
    private val createSession: ConversationSessionFactory,
    private val access: SessionAccess,
    dispatcher: CoroutineDispatcher,
) {
    private class Loaded(val session: ConversationSession) {
        var observer: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val local = MutableStateFlow(ConversationLocalState(ChatState(phase = ChatPhase.NotStarted, sessionId = location.id)))
    private val resource = MutableStateFlow<Loaded?>(null)
    private val native = resource.flatMapLatest { it?.session?.state?.map { it.chat } ?: flowOf(null) }.distinctUntilChanged()
    val state: StateFlow<ConversationLifecycleState> = combine(local, native, ::conversationLifecycleState)
        .stateIn(scope, SharingStarted.Eagerly, conversationLifecycleState(local.value, null))

    private fun currentState() = conversationLifecycleState(local.value, resource.value?.session?.state?.value?.chat)

    suspend fun awaitPublished() {
        combine(state, local, native, access.state) { published, _, _, admission ->
            admission.availability == SessionAvailability.Retired || published == currentState()
        }.first { it }
    }

    @IgnorableReturnValue
    private fun unload(): ConversationSession? {
        val previous = resource.value
        local.value = local.value.copy(retained = currentState().chat.copy(pendingControl = null), failure = null, rejectedPrompt = null)
        resource.value = null
        previous?.observer?.cancel()
        previous?.session?.close()
        return previous?.session
    }

    private fun ensureLoaded(): ConversationSession {
        resource.value?.session?.let { if (it.state.value.chat.phase != ChatPhase.Failed) return it }
        unload()
        local.value = local.value.copy(retained = currentState().chat.copy(phase = ChatPhase.Starting, error = null, agentBusy = false), failure = null, rejectedPrompt = null)
        val opened = createSession(location.directory, location.id, location.cwd)
        val loaded = Loaded(opened)
        resource.value = loaded
        loaded.observer = scope.launch {
            opened.state.map { it.chat }.distinctUntilChanged().collect {
                access.update {
                    if (resource.value !== loaded) return@update
                    val observed = opened.state.value.chat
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
        return opened
    }

    suspend fun open(): Result<ConversationSession, String> = access.open { Result.Success(ensureLoaded()) }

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

    suspend fun send(prompt: String, images: List<ChatImage>): Boolean = access.send {
        if ((prompt.isBlank() && images.isEmpty()) || local.value.pendingPrompt != null) return@send false
        val opened = ensureLoaded()
        when (opened.state.value.chat.phase) {
            ChatPhase.Starting -> local.value = local.value.copy(pendingPrompt = ChatPrompt(prompt, images.toList()))
            ChatPhase.Ready -> if (!opened.send(prompt, images)) return@send false
            else -> return@send false
        }
        true
    }

    suspend fun loadOlder() = access.loadHistory {
        val opened = ensureLoaded()
        if (opened.state.value.chat.phase == ChatPhase.Starting) local.value = local.value.copy(pendingHistory = true)
        else opened.loadOlder()
    }

    suspend fun steer(prompt: String, images: List<ChatImage>): Boolean = access.steer {
        resource.value?.session?.steer(prompt, images) ?: false
    }

    suspend fun control(action: ChatControl): Boolean = access.control(action) {
        resource.value?.session?.control(action) ?: false
    }

    suspend fun submitScheduled(opened: ConversationSession, prompt: String, dispatch: PromptDispatch): Result<Boolean, String> = access.open {
        if (resource.value?.session !== opened) return@open Result.Failure("The session is unavailable.")
        val current = opened.state.value.chat
        if (local.value.pendingPrompt != null || current.phase != ChatPhase.Ready || current.loadingHistory) return@open Result.Success(false)
        if (!dispatch(location.id) { opened.send(prompt, origin = ConversationOrigin.Scheduled) }.getOrElse { return@open Result.Failure(it) }) return@open Result.Success(false)
        Result.Success(true)
    }

    suspend fun finishScheduled(opened: ConversationSession?): ConversationSession? = access.inspect {
        val owned = opened != null && resource.value?.session === opened
        if (owned) {
            unload()
            val retained = local.value.retained
            local.value = local.value.copy(retained = retained.copy(phase = if (retained.phase == ChatPhase.Failed) ChatPhase.Failed else ChatPhase.Ready, agentBusy = false,
                activity = PiActivity.Idle, requiresDeviceControlAccess = false))
        }
        opened.takeIf { owned }
    }

    suspend fun model() = access.inspect { currentState().chat.model }

    suspend fun prepareBackup(): Boolean = access.prepareBackup {
        val current = resource.value?.session?.state?.value?.chat
        local.value.pendingPrompt == null && !local.value.pendingHistory &&
            current?.phase != ChatPhase.Starting && current?.phase != ChatPhase.Responding && current?.loadingHistory != true && current?.pendingControl == null
    }

    suspend fun unloadForDeletion(): ConversationSession? = access.unloadForDeletion { unload() }

    suspend fun retire() = access.retire {
        unload()
        scope.cancel()
    }
}
