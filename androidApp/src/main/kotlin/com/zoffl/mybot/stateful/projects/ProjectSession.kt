package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ProjectSessionState(
    val id: String,
    val cwd: String,
    val chat: ChatState = ChatState(phase = ChatPhase.NotStarted, sessionId = id),
    val activity: ChatPhase? = null,
    val scheduled: Int = 0,
    val pending: Boolean = false,
)

private data class ProjectSessionLocalState(
    val id: String,
    val cwd: String,
    val retained: ChatState = ChatState(phase = ChatPhase.NotStarted, sessionId = id),
    val scheduled: Int = 0,
    val pending: Boolean = false,
    val notice: String? = null,
    val failure: String? = null,
    val rejectedPrompt: ChatPrompt? = null,
)

private fun projectSessionState(local: ProjectSessionLocalState, native: ChatState?): ProjectSessionState {
    val source = when {
        native == null -> local.retained
        native.phase == ChatPhase.Starting -> local.retained.copy(phase = ChatPhase.Starting, error = null,
            agentBusy = false, requiresDeviceControlAccess = native.requiresDeviceControlAccess)
        else -> native.copy(sessionId = local.id)
    }
    val chat = when {
        local.failure != null -> source.copy(phase = ChatPhase.Failed, error = local.failure)
        local.notice != null -> source.copy(error = local.notice)
        else -> source
    }.let { if (local.rejectedPrompt == null) it else it.copy(rejectedPrompt = local.rejectedPrompt) }
    val activity = native?.let {
        if (it.agentBusy || it.loadingHistory || it.phase == ChatPhase.Responding) ChatPhase.Responding else it.phase
    }
    return ProjectSessionState(local.id, local.cwd, chat, activity, local.scheduled, local.pending)
}

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSession(
    private val location: SessionLocation,
    private val createSession: ConversationSessionFactory,
    private val waitForIdle: SessionIdleWaiter,
    private val idleTimeoutMillis: Long,
    dispatcher: CoroutineDispatcher,
) {
    private enum class Availability { Open, Deleting, Retired }
    private class Loaded(val session: ConversationSession) {
        var observer: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private val turns = Mutex()
    private val local = MutableStateFlow(ProjectSessionLocalState(location.id, location.cwd))
    private val resource = MutableStateFlow<Loaded?>(null)
    private val native = resource.flatMapLatest { it?.session?.state ?: flowOf(null) }
    val state: StateFlow<ProjectSessionState> = combine(local, native, ::projectSessionState)
        .stateIn(scope, SharingStarted.Eagerly, projectSessionState(local.value, null))
    private val membership = MutableStateFlow(Availability.Open)
    private var availability: Availability
        get() = membership.value
        set(value) { membership.value = value }
    private var loaded: Loaded?
        get() = resource.value
        set(value) { resource.value = value }
    private var pendingPrompt: ChatPrompt? = null
    private var pendingHistory = false
    private val jobs = mutableSetOf<Job>()
    private var visible = false
    private var backingUp = false
    private var idleJob: Job? = null
    private var idleVersion = 0L

    private fun publishLocal() {
        local.value = local.value.copy(scheduled = jobs.size, pending = pendingPrompt != null || pendingHistory)
    }

    private fun currentState() = projectSessionState(local.value, loaded?.session?.state?.value)

    private suspend fun awaitPublished() {
        combine(state, local, native, membership) { published, currentLocal, currentNative, currentMembership ->
            currentMembership == Availability.Retired || published == projectSessionState(currentLocal, currentNative)
        }.first { it }
    }

    @IgnorableReturnValue
    private fun unload(): ConversationSession? {
        idleVersion++
        idleJob?.cancel()
        idleJob = null
        val previous = loaded
        local.value = local.value.copy(retained = currentState().chat, notice = null, failure = null, rejectedPrompt = null)
        loaded = null
        previous?.observer?.cancel()
        previous?.session?.close()
        publishLocal()
        return previous?.session
    }

    @IgnorableReturnValue
    private fun ensureLoaded(): ConversationSession {
        loaded?.session?.let { if (it.state.value.phase != ChatPhase.Failed) return it }
        unload()
        local.value = local.value.copy(retained = currentState().chat.copy(phase = ChatPhase.Starting, error = null, agentBusy = false), notice = null, failure = null, rejectedPrompt = null)
        val opened = createSession(location.directory, location.id, location.cwd)
        val resource = Loaded(opened)
        loaded = resource
        publishLocal()
        resource.observer = scope.launch {
            opened.state.collect {
                mutex.withLock {
                    if (availability == Availability.Retired || loaded !== resource) return@withLock
                    val observed = opened.state.value
                    local.value = local.value.copy(notice = null, failure = null, rejectedPrompt = null)
                    if (observed.phase == ChatPhase.Ready) {
                        pendingPrompt?.let { prompt ->
                            if (opened.send(prompt.text, prompt.images)) pendingPrompt = null
                        }
                        if (pendingHistory) {
                            pendingHistory = false
                            opened.loadOlder()
                        }
                    } else if (observed.phase == ChatPhase.Failed) {
                        pendingPrompt?.let { local.value = local.value.copy(rejectedPrompt = it) }
                        pendingPrompt = null
                        pendingHistory = false
                    }
                    publishLocal()
                    updateIdle()
                }
            }
        }
        return opened
    }

    suspend fun open(): Result<ConversationSession, String> = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (availability != Availability.Open) return@withLock Result.Failure("The session is unavailable.")
        Result.Success(ensureLoaded()).also { publishLocal(); updateIdle(touched = true) }
    }

    suspend fun setUiVisible(value: Boolean, selected: Boolean = false) = mutex.withLock {
        if (availability == Availability.Retired) return@withLock
        visible = value
        if (value && selected && loaded == null && currentState().chat.phase != ChatPhase.NotStarted && availability == Availability.Open) ensureLoaded()
        publishLocal()
        updateIdle(touched = true)
    }

    suspend fun fail(message: String) = mutex.withLock {
        if (availability == Availability.Retired) return@withLock
        local.value = local.value.copy(failure = message)
        publishLocal()
    }

    suspend fun showError(message: String) = mutex.withLock {
        local.value = local.value.copy(notice = message)
        publishLocal()
    }

    suspend fun send(prompt: String, images: List<ChatImage>): Boolean = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (availability != Availability.Open || backingUp || (prompt.isBlank() && images.isEmpty()) || pendingPrompt != null || jobs.isNotEmpty()) return@withLock false
        val opened = ensureLoaded()
        val phase = opened.state.value.phase
        when (phase) {
            ChatPhase.Starting -> pendingPrompt = ChatPrompt(prompt, images.toList())
            ChatPhase.Ready -> if (!opened.send(prompt, images)) return@withLock false
            else -> return@withLock false
        }
        publishLocal()
        updateIdle(touched = true)
        true
    }

    suspend fun loadOlder() = mutex.withLock {
        if (availability != Availability.Open || backingUp) return@withLock
        val opened = ensureLoaded()
        if (opened.state.value.phase == ChatPhase.Starting) pendingHistory = true else opened.loadOlder()
        publishLocal()
        updateIdle(touched = true)
    }

    suspend fun acquireScheduled(job: Job): Result<Unit, String> = mutex.withLock {
        if (availability != Availability.Open || backingUp) return@withLock Result.Failure("The session is unavailable.")
        jobs.add(job)
        publishLocal()
        updateIdle(touched = true)
        Result.Success(Unit)
    }

    suspend fun <T> withScheduledTurn(action: suspend (ScheduledTurn) -> Result<T, String>): Result<T, String> =
        turns.withLock { action(ScheduledTurn()) }

    suspend fun releaseScheduled(job: Job) = withContext(NonCancellable) {
        mutex.withLock {
            jobs.remove(job)
            publishLocal()
            updateIdle(touched = true)
        }
    }

    inner class ScheduledTurn {
        private var accepted: ConversationSession? = null
        suspend fun open(): Result<ConversationSession, String> = this@ProjectSession.open()

        suspend fun submit(opened: ConversationSession, prompt: String, dispatch: PromptDispatch): Result<Boolean, String> {
            val result = mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (availability != Availability.Open || loaded?.session !== opened) return@withLock Result.Failure("The session is unavailable.")
                val current = opened.state.value
                if (pendingPrompt != null || current.phase != ChatPhase.Ready || current.loadingHistory) return@withLock Result.Success(false)
                if (!dispatch(location.id) { opened.send(prompt, origin = ConversationOrigin.Scheduled) }.getOrElse { return@withLock Result.Failure(it) }) return@withLock Result.Success(false)
                accepted = opened
                publishLocal()
                Result.Success(true)
            }
            if (result is Result.Success && result.value) withContext(NonCancellable) { awaitPublished() }
            return result
        }

        suspend fun finish(): Unit = withContext(NonCancellable) {
            val closing = mutex.withLock {
                val submitted = accepted
                accepted = null
                val interrupted = submitted != null && loaded?.session === submitted &&
                    (submitted.state.value.phase == ChatPhase.Responding || submitted.state.value.agentBusy)
                if (interrupted) {
                    unload()
                    local.value = local.value.copy(retained = local.value.retained.copy(phase = ChatPhase.Ready, agentBusy = false, activity = PiActivity.Idle, requiresDeviceControlAccess = false))
                    publishLocal()
                }
                submitted.takeIf { interrupted }
            }
            closing?.awaitClosed(location.id)?.handleFailure { fail(it) }
            awaitPublished()
        }
    }

    suspend fun beginClear(): Boolean = mutex.withLock {
        if (availability != Availability.Open || jobs.isNotEmpty()) return@withLock false
        availability = Availability.Deleting
        true
    }

    suspend fun providerContext(): ProviderContext = mutex.withLock {
        ProviderContext(location.id, location.cwd, currentState().chat.model)
    }

    suspend fun prepareBackup(): Boolean = mutex.withLock {
        val current = loaded?.session?.state?.value
        if (availability != Availability.Open || jobs.isNotEmpty() || pendingPrompt != null || pendingHistory ||
            current?.phase == ChatPhase.Starting || current?.phase == ChatPhase.Responding || current?.loadingHistory == true) return@withLock false
        backingUp = true
        true
    }

    suspend fun finishBackup() = mutex.withLock {
        backingUp = false
        updateIdle()
    }

    suspend fun markDeleting() = mutex.withLock {
        if (availability != Availability.Retired) availability = Availability.Deleting
    }

    suspend fun unloadForDeletion(): ConversationSession? = mutex.withLock {
        jobs.toList().forEach { it.cancel() }
        unload()
    }

    suspend fun restore() = mutex.withLock {
        if (availability == Availability.Deleting) availability = Availability.Open
        updateIdle()
    }

    suspend fun retire() = mutex.withLock {
        availability = Availability.Retired
        jobs.toList().forEach { it.cancel() }
        unload()
        scope.cancel()
    }

    private fun idle(): Boolean {
        val current = loaded?.session?.state?.value ?: return false
        return availability == Availability.Open && !visible && current.phase in setOf(ChatPhase.Ready, ChatPhase.Failed) &&
            !current.loadingHistory && pendingPrompt == null && !pendingHistory && jobs.isEmpty()
    }

    private fun updateIdle(touched: Boolean = false) {
        if (touched || !idle()) {
            idleVersion++
            idleJob?.cancel()
            idleJob = null
        }
        if (idle() && idleJob == null) {
            val resource = loaded
            val version = idleVersion
            idleJob = scope.launch {
                waitForIdle(idleTimeoutMillis)
                mutex.withLock {
                    if (idleVersion != version || loaded !== resource) return@withLock
                    if (idle() && !backingUp) unload() else {
                        idleJob = null
                        updateIdle()
                    }
                }
            }
        }
    }
}
