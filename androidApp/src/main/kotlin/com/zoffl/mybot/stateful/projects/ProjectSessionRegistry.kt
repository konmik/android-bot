package com.zoffl.mybot.stateful.projects

import kotlin.IgnorableReturnValue
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatContext
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.PiActivity

fun interface ConversationSessionFactory {
    operator fun invoke(directory: File?, id: String, cwd: String): ConversationSession
}

fun interface RuntimeRetention {
    suspend operator fun invoke(): Result<AutoCloseable, String>
}

fun interface SessionIdleWaiter {
    suspend operator fun invoke(millis: Long)
}

fun interface DeleteScheduledDirectory {
    suspend operator fun invoke(cwd: String): Result<Unit, String>
}

data class ProjectSessionRegistryState(
    val chat: ChatState = ChatState(phase = ChatPhase.NotStarted),
    val projects: ProjectsState = ProjectsState(),
    val lifecycle: ChatPhase = ChatPhase.NotStarted,
)

private data class ProjectSessionActivity(
    val chat: ChatState = ChatState(phase = ChatPhase.NotStarted),
    val lifecycle: ChatPhase = ChatPhase.NotStarted,
)

private fun projectSessionRegistryState(activity: ProjectSessionActivity, projects: ProjectsState) =
    ProjectSessionRegistryState(activity.chat, projects, activity.lifecycle)

class ProjectSessionRegistry(
    private val repository: ProjectRepository,
    private val reservations: AgentRuntimeReservations,
    private val idleTimeoutMillis: Long = 900_000,
    private val retainRuntime: RuntimeRetention,
    private val createSession: ConversationSessionFactory,
    private val waitForIdle: SessionIdleWaiter,
    private val dispatcher: CoroutineDispatcher,
) : ChatProjects {
    private class Entry(val id: String, val directory: File?, val cwd: String) : ChatContext {
        var session: ConversationSession? = null
        var observer: Job? = null
        var idleJob: Job? = null
        var idleVersion = 0L
        private val mutableState = MutableStateFlow(ChatState(phase = ChatPhase.NotStarted, sessionId = id))
        override val state = mutableState.asStateFlow()
        var snapshot: ChatState
            get() = mutableState.value
            set(value) { mutableState.value = value }
        var pendingPrompt: ChatPrompt? = null
        var pendingHistory = false
        val turns = Mutex()
        val scheduled get() = jobs.size
        val jobs = mutableSetOf<Job>()
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutableState = MutableStateFlow(ProjectSessionActivity())
    override val state = combine(mutableState, repository.state, ::projectSessionRegistryState)
        .stateIn(scope, SharingStarted.Eagerly, projectSessionRegistryState(mutableState.value, repository.state.value))
    private val mutex = Mutex()
    private val processLock = Any()
    private val initialized = CompletableDeferred<Result<Unit, String>>()
    private val entries = mutableMapOf<String, Entry>()
    private val deletingSessions = mutableSetOf<String>()
    private var selected: Entry? = null
    private val uiVisible = MutableStateFlow(false)
    private var closed = false
    private var backingUp = false

    fun context(sessionId: String): Result<ChatContext, String> = synchronized(processLock) {
        val entry = entries[sessionId] ?: return@synchronized Result.Failure("The chat context is unavailable.")
        Result.Success(entry)
    }

    suspend fun providerContext(): Result<ProviderContext, String> {
        initialized.await().getOrElse { return Result.Failure(it) }
        return synchronized(processLock) {
            if (closed) return@synchronized Result.Failure("The project session is unavailable.")
            val entry = selected ?: return@synchronized Result.Failure("The project session is unavailable.")
            Result.Success(ProviderContext(entry.id, entry.cwd, entry.snapshot.model))
        }
    }


    init {
        scope.launch {
            val result = if (idleTimeoutMillis <= 0) Result.Failure("The idle timeout must be positive.")
                else mutex.withLock { selectEntry(repository.state.value.selectedId).map { Unit } }
            initialized.complete(result)
            if (result is Result.Failure) publishFailure(result.error)
        }
        scope.launch {
            uiVisible.collectLatest { visible ->
                if (visible) {
                    val retained = withContext(NonCancellable) { retainRuntime() }
                    if (retained is Result.Failure) {
                        publishFailure(retained.error)
                        return@collectLatest
                    }
                    val owner = (retained as Result.Success).value
                    try { awaitCancellation() } finally { owner.close() }
                }
            }
        }
    }

    private fun publishFailure(message: String) = synchronized(processLock) {
        if (!closed) {
            selected?.let { it.snapshot = it.snapshot.copy(phase = ChatPhase.Failed, error = message) }
            mutableState.update { it.copy(chat = selected?.snapshot ?: it.chat.copy(phase = ChatPhase.Failed, error = message)) }
            updateLifecycle()
        }
    }

    fun setUiVisible(visible: Boolean) = synchronized(processLock) {
        if (closed || uiVisible.value == visible) return@synchronized
        uiVisible.value = visible
        if (visible) {
            selected?.takeIf { it.session == null && it.snapshot.phase != ChatPhase.NotStarted }?.let {
                ensureLoaded(it)
                mutableState.update { current -> current.copy(chat = it.snapshot) }
            }
        }
        entries.values.forEach { updateIdle(it, touched = true) }
        updateLifecycle()
    }

    suspend fun <T> changeProjects(action: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatcher) {
        mutex.withLock {
            if (synchronized(processLock) { closed }) return@withLock Result.Failure("The session is closed.")
            action()
        }
    }

    override suspend fun select(projectId: String?): Result<Unit, String> = changeProjects {
        openProject(projectId).getOrElse { return@changeProjects Result.Failure(it) }
        awaitSelection()
        Result.Success(Unit)
    }

    private suspend fun awaitSelection() {
        val sessionId = synchronized(processLock) { selected?.id }
        val projectId = repository.state.value.selectedId
        state.first { it.chat.sessionId == sessionId && it.projects.selectedId == projectId }
    }

    suspend fun removeDirectory(
        cwd: String,
        knownIds: Set<String>,
        beforeRemove: suspend () -> Result<Unit, String>,
        removeRecords: () -> Result<Unit, String>,
    ): Result<Unit, String> = withContext(NonCancellable) {
        val ids = synchronized(processLock) {
            (knownIds + entries.values.filter { it.cwd == cwd || it.cwd.startsWith("$cwd/") }.map { it.id }).toSet().also {
                deletingSessions.addAll(it)
            }
        }
        try {
            beforeRemove().getOrElse { return@withContext Result.Failure(it) }
            val closing = synchronized(processLock) {
                ids.mapNotNull { entries[it] }.map { entry ->
                    entry.jobs.toList().forEach { it.cancel() }
                    (entry.id to entry.session).also { unload(entry) }
                }
            }
            closing.forEach { (sessionId, session) ->
                session?.awaitClosed(sessionId)?.getOrElse { return@withContext Result.Failure(it) }
                reservations.awaitAvailable(sessionId).getOrElse { return@withContext Result.Failure(it) }
            }
            synchronized(processLock) {
                removeRecords().getOrElse { return@synchronized Result.Failure(it) }
                ids.forEach { entries.remove(it) }
                if (selected?.id in ids) openProject(null).getOrElse { return@synchronized Result.Failure(it) }
                updateLifecycle()
                Result.Success(Unit)
            }
        } finally {
            synchronized(processLock) { deletingSessions.removeAll(ids) }
        }
    }

    override suspend fun clear(): Result<Unit, String> = withContext(dispatcher) {
        mutex.withLock {
            val project = repository.state.value.selected
            val result = synchronized(processLock) {
                if (closed) return@synchronized Result.Failure("The session is closed.")
                if (selected?.scheduled != 0) {
                    val message = "The chat has scheduled work in progress."
                    selected?.let { it.snapshot = it.snapshot.copy(error = message) }
                    mutableState.update { it.copy(chat = selected?.snapshot ?: it.chat.copy(error = message)) }
                    return@synchronized Result.Failure(message)
                }
                repository.clearSession().getOrElse { return@synchronized Result.Failure(it) }
                selected?.let { entries.remove(it.id); unload(it) }
                selected = null
                openProject(project?.id)
            }
            if (result is Result.Success) awaitSelection()
            result
        }
    }

    private fun openProject(id: String?): Result<Unit, String> = synchronized(processLock) {
        val entry = selectEntry(id).getOrElse { return@synchronized Result.Failure(it) }
        ensureLoaded(entry)
        mutableState.update { it.copy(chat = entry.snapshot) }
        updateIdle(entry, touched = true)
        updateLifecycle()
        Result.Success(Unit)
    }

    private fun selectEntry(id: String?): Result<Entry, String> = synchronized(processLock) {
        if (closed) return@synchronized Result.Failure("The session is closed.")
        val location = repository.select(id).getOrElse { return@synchronized Result.Failure(it) }
        val entry = entries.getOrPut(location.id) { Entry(location.id, location.directory, location.cwd) }
        val previous = selected
        selected = entry
        if (previous !== entry && previous != null) updateIdle(previous, touched = true)
        mutableState.update { it.copy(chat = entry.snapshot) }
        updateIdle(entry, touched = true)
        updateLifecycle()
        Result.Success(entry)
    }

    @IgnorableReturnValue
    private fun ensureLoaded(entry: Entry): ConversationSession {
        entry.session?.let {
            if (it.state.value.phase != ChatPhase.Failed) return it
            unload(entry)
        }
        entry.snapshot = entry.snapshot.copy(phase = ChatPhase.Starting, error = null, agentBusy = false)
        val opened = createSession(entry.directory, entry.id, entry.cwd)
        entry.session = opened
        entry.observer = scope.launch {
            opened.state.collect {
                synchronized(processLock) {
                    if (closed || entries[entry.id] !== entry || entry.session !== opened) return@collect
                    val state = opened.state.value
                    entry.snapshot = if (state.phase == ChatPhase.Starting) {
                        entry.snapshot.copy(phase = ChatPhase.Starting, requiresDeviceControlAccess = state.requiresDeviceControlAccess)
                    } else state.copy(sessionId = entry.id)
                    if (state.phase == ChatPhase.Ready) {
                        entry.pendingPrompt?.let { prompt ->
                            if (opened.send(prompt.text, prompt.images)) entry.pendingPrompt = null
                            entry.snapshot = opened.state.value.copy(sessionId = entry.id)
                        }
                        if (entry.pendingHistory) {
                            entry.pendingHistory = false
                            opened.loadOlder()
                            entry.snapshot = opened.state.value.copy(sessionId = entry.id)
                        }
                    } else if (state.phase == ChatPhase.Failed) {
                        entry.pendingPrompt?.let { entry.snapshot = entry.snapshot.copy(rejectedPrompt = it) }
                        entry.pendingPrompt = null
                        entry.pendingHistory = false
                    }
                    if (selected === entry) mutableState.update { it.copy(chat = entry.snapshot) }
                    updateIdle(entry)
                    updateLifecycle()
                }
            }
        }
        return opened
    }

    private fun folderEntry(cwd: String): Result<Entry, String> {
        val location = repository.forDirectory(cwd).getOrElse { return Result.Failure(it) }
        return Result.Success(entries.getOrPut(location.id) { Entry(location.id, location.directory, cwd) })
    }

    inner class ScheduledTurn(id: String) {
        private val entry = entries.getValue(id)
        suspend fun open(): Result<ConversationSession, String> {
            val context = currentCoroutineContext()
            return synchronized(processLock) {
                context.ensureActive()
                if (closed || entry.id in deletingSessions || entries[entry.id] !== entry) return@synchronized Result.Failure("The session is unavailable.")
                Result.Success(ensureLoaded(entry))
            }
        }

        suspend fun submit(opened: ConversationSession, prompt: String, dispatch: PromptDispatch): Result<Boolean, String> {
            val context = currentCoroutineContext()
            return synchronized(processLock) {
                context.ensureActive()
                if (entry.session !== opened || entry.id in deletingSessions) return@synchronized Result.Failure("The session is unavailable.")
                val state = opened.state.value
                if (entry.pendingPrompt != null || state.phase != ChatPhase.Ready || state.loadingHistory) return@synchronized Result.Success(false)
                if (!dispatch(entry.id) { opened.send(prompt, origin = ConversationOrigin.Scheduled) }.getOrElse { return@synchronized Result.Failure(it) }) return@synchronized Result.Success(false)
                entry.snapshot = opened.state.value.copy(sessionId = entry.id)
                if (selected === entry) mutableState.update { it.copy(chat = entry.snapshot) }
                updateLifecycle()
                Result.Success(true)
            }
        }

        suspend fun finish(submitted: ConversationSession?) {
            val closing = synchronized(processLock) {
                val interrupted = submitted != null && entry.session === submitted &&
                    (submitted.state.value.phase == ChatPhase.Responding || submitted.state.value.agentBusy)
                if (interrupted) {
                    unload(entry)
                    entry.snapshot = entry.snapshot.copy(phase = ChatPhase.Ready, agentBusy = false,
                        activity = PiActivity.Idle, requiresDeviceControlAccess = false)
                    if (selected === entry) mutableState.update { it.copy(chat = entry.snapshot) }
                }
                submitted.takeIf { interrupted }
            }
            closing?.awaitClosed(entry.id)?.getOrElse { publishFailure(it) }
        }
    }

    suspend fun <T> withScheduledTurn(cwd: String, action: suspend (ScheduledTurn) -> Result<T, String>): Result<T, String> {
        initialized.await().getOrElse { return Result.Failure(it) }
        val job = currentCoroutineContext()[Job] ?: return Result.Failure("The scheduled job is unavailable.")
        val selectedEntry = mutex.withLock {
            synchronized(processLock) {
                if (closed) return@synchronized Result.Failure("The session is unavailable.")
                val entry = folderEntry(cwd).getOrElse { return@synchronized Result.Failure(it) }
                if (entry.id in deletingSessions) return@synchronized Result.Failure("The folder is being deleted.")
                entry.jobs.add(job)
                updateIdle(entry, touched = true)
                Result.Success(entry to ScheduledTurn(entry.id))
            }
        }
        val (entry, turn) = selectedEntry.getOrElse { return Result.Failure(it) }
        try { return entry.turns.withLock { action(turn) } }
        finally {
            synchronized(processLock) {
                entry.jobs.remove(job)
                updateIdle(entry, touched = true)
                updateLifecycle()
            }
        }
    }

    private fun idle(entry: Entry): Boolean {
        val state = entry.session?.state?.value ?: return false
        return !uiVisible.value && state.phase in setOf(ChatPhase.Ready, ChatPhase.Failed) &&
            !state.loadingHistory &&
            entry.pendingPrompt == null && !entry.pendingHistory && entry.scheduled == 0
    }

    private fun updateIdle(entry: Entry, touched: Boolean = false) {
        if (touched || !idle(entry)) {
            entry.idleVersion++
            entry.idleJob?.cancel()
            entry.idleJob = null
        }
        if (idle(entry) && entry.idleJob == null) {
            val opened = entry.session
            val version = entry.idleVersion
            entry.idleJob = scope.launch {
                waitForIdle(idleTimeoutMillis)
                synchronized(processLock) {
                    if (entry.idleVersion != version) return@synchronized
                    if (!closed && !backingUp && entries[entry.id] === entry && entry.session === opened && idle(entry)) {
                        unload(entry)
                        updateLifecycle()
                    } else if (entries[entry.id] === entry && entry.session === opened) {
                        entry.idleJob = null
                        updateIdle(entry)
                    }
                }
            }
        }
    }

    private fun unload(entry: Entry) {
        entry.idleVersion++
        entry.idleJob?.cancel()
        entry.idleJob = null
        entry.observer?.cancel()
        entry.observer = null
        val opened = entry.session
        entry.session = null
        opened?.close()
    }

    private fun updateLifecycle() {
        val states = entries.values.mapNotNull { it.session?.state?.value }
        val phase = when {
            states.any { it.phase == ChatPhase.Responding || it.agentBusy || it.loadingHistory } -> ChatPhase.Responding
            states.any { it.phase == ChatPhase.Starting } -> ChatPhase.Starting
            states.any { it.phase == ChatPhase.Ready } -> ChatPhase.Ready
            states.any { it.phase == ChatPhase.Failed } -> ChatPhase.Failed
            else -> mutableState.value.chat.phase
        }
        mutableState.update { it.copy(lifecycle = phase) }
    }

    suspend fun <T> whenQuiescent(action: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatcher) {
        val message = "Actions are running. Wait until they finish before backing up."
        if (!mutex.tryLock()) return@withContext Result.Failure(message)
        try {
            synchronized(processLock) {
                if (closed) return@synchronized Result.Failure("The session is closed.")
                if (reservations.hasClosingSessions() || entries.values.any {
                    val state = it.session?.state?.value
                    it.scheduled > 0 || it.pendingPrompt != null || it.pendingHistory || state?.phase == ChatPhase.Starting ||
                        state?.phase == ChatPhase.Responding || state?.loadingHistory == true
                }) return@synchronized Result.Failure(message)
                backingUp = true
                Result.Success(Unit)
            }.getOrElse { return@withContext Result.Failure(it) }
            try { action() } finally { synchronized(processLock) { backingUp = false } }
        } finally { mutex.unlock() }
    }

    @IgnorableReturnValue
    fun send(prompt: String, images: List<ChatImage> = emptyList()): Boolean = synchronized(processLock) {
        val sessionId = selected?.id ?: return@synchronized false
        send(sessionId, prompt, images)
    }

    @IgnorableReturnValue
    fun send(sessionId: String, prompt: String, images: List<ChatImage> = emptyList()): Boolean = synchronized(processLock) {
        if (backingUp || closed || (prompt.isBlank() && images.isEmpty())) return@synchronized false
        val entry = selected?.takeIf { it.id == sessionId } ?: return@synchronized false
        if (entry.id in deletingSessions) return@synchronized false
        if (entry.pendingPrompt != null || entry.scheduled > 0) return@synchronized false
        val opened = ensureLoaded(entry)
        val phase = opened.state.value.phase
        when (phase) {
            ChatPhase.Starting -> entry.pendingPrompt = ChatPrompt(prompt, images.toList())
            ChatPhase.Ready -> if (!opened.send(prompt, images)) return@synchronized false
            else -> return@synchronized false
        }
        entry.snapshot = if (phase == ChatPhase.Starting) entry.snapshot else opened.state.value.copy(sessionId = entry.id)
        mutableState.update { it.copy(chat = entry.snapshot) }
        updateIdle(entry, touched = true)
        updateLifecycle()
        true
    }

    fun loadOlder() {
        synchronized(processLock) { selected?.let { loadOlder(it.id) } }
    }

    fun loadOlder(sessionId: String) = synchronized(processLock) {
        if (backingUp || closed) return@synchronized
        val entry = selected?.takeIf { it.id == sessionId } ?: return@synchronized
        if (entry.id in deletingSessions) return@synchronized
        val opened = ensureLoaded(entry)
        if (opened.state.value.phase == ChatPhase.Starting) entry.pendingHistory = true
        else opened.loadOlder()
        updateIdle(entry, touched = true)
    }

    fun close() {
        synchronized(processLock) {
            if (closed) return
            closed = true
            initialized.complete(Result.Failure("The project session is unavailable."))
            entries.values.flatMap { it.jobs }.forEach { it.cancel() }
            entries.values.forEach(::unload)
            entries.clear()
            scope.cancel()
        }
    }
}
