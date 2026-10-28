package com.zoffl.mybot.projects

import com.zoffl.mybot.backup.BackupBusyException
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatPrompt
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ConversationSession
import com.zoffl.mybot.runtime.AgentRuntime
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import com.zoffl.mybot.schedule.PromptDispatch

internal fun interface ConversationSessionFactory {
    operator fun invoke(directory: File?, id: String, cwd: String): ConversationSession
}

internal fun interface RuntimeRetention {
    suspend operator fun invoke(): AutoCloseable
}

internal fun interface SessionIdleWaiter {
    suspend operator fun invoke(millis: Long)
}

internal fun interface DeleteScheduledDirectory {
    suspend operator fun invoke(cwd: String)
}

class ProjectSessions internal constructor(
    private val repository: ProjectRepository,
    private val idleTimeoutMillis: Long = 900_000,
    private val retainRuntime: RuntimeRetention,
    private val createSession: ConversationSessionFactory,
    private val waitForIdle: SessionIdleWaiter,
) : com.zoffl.mybot.chat.ChatProjects {
    internal class Entry(val id: String, val directory: File?, val cwd: String) {
        var session: ConversationSession? = null
        var observer: Job? = null
        var idleJob: Job? = null
        var idleVersion = 0L
        var state = ChatState(phase = ChatPhase.NotStarted, sessionId = id)
        var pendingPrompt: ChatPrompt? = null
        var pendingHistory = false
        val turns = Mutex()
        var scheduled = 0
        val jobs = mutableSetOf<Job>()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val projects = repository.state
    private val mutableState = MutableStateFlow(ChatState(phase = ChatPhase.NotStarted))
    override val state = mutableState.asStateFlow()
    private val mutableLifecycle = MutableStateFlow(ChatPhase.NotStarted)
    val lifecycle = mutableLifecycle.asStateFlow()
    private val mutex = Mutex()
    private val processLock = Any()
    private val initialized = CompletableDeferred<Unit>()
    private val entries = mutableMapOf<String, Entry>()
    private val deletingSessions = mutableSetOf<String>()
    private var selected: Entry? = null
    private val uiVisible = MutableStateFlow(false)
    private var closed = false
    private var backingUp = false
    val chatSessionId get() = repository.chatSessionId

    suspend fun providerContext(): com.zoffl.mybot.settings.ProviderContext {
        initialized.await()
        return synchronized(processLock) {
            check(!closed) { "The project session is unavailable." }
            val entry = checkNotNull(selected) { "The project session is unavailable." }
            com.zoffl.mybot.settings.ProviderContext(entry.id, entry.cwd, entry.state.model)
        }
    }


    init {
        require(idleTimeoutMillis > 0)
        scope.launch {
            try {
                mutex.withLock { selectEntry(repository.state.value.selectedId) }
                initialized.complete(Unit)
            } catch (error: CancellationException) {
                initialized.completeExceptionally(IllegalStateException("The project session is unavailable.", error))
                throw error
            } catch (error: Exception) {
                initialized.completeExceptionally(error)
                synchronized(processLock) {
                    mutableState.value = ChatState(phase = ChatPhase.Failed, error = error.message ?: "Could not open the project.")
                    updateLifecycle()
                }
            }
        }
        scope.launch {
            uiVisible.collectLatest { visible ->
                if (visible) {
                    var owner: AutoCloseable? = null
                    try {
                        withContext(NonCancellable) { owner = retainRuntime() }
                        awaitCancellation()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        synchronized(processLock) {
                            if (!closed) {
                                mutableState.value = mutableState.value.copy(phase = ChatPhase.Failed,
                                    error = error.message ?: "Could not open the project.")
                                updateLifecycle()
                            }
                        }
                    } finally {
                        owner?.close()
                    }
                }
            }
        }
    }

    fun setUiVisible(visible: Boolean) = synchronized(processLock) {
        if (closed || uiVisible.value == visible) return@synchronized
        uiVisible.value = visible
        if (visible) {
            selected?.takeIf { it.session == null && it.state.phase != ChatPhase.NotStarted }?.let {
                ensureLoaded(it)
                mutableState.value = it.state
            }
        }
        entries.values.forEach { updateIdle(it, touched = true) }
        updateLifecycle()
    }

    internal suspend fun <T> changeProjects(action: suspend () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            synchronized(processLock) { check(!closed) { "The session is closed." } }
            action()
        }
    }

    override suspend fun select(projectId: String?) = changeProjects { openProject(projectId) }

    internal suspend fun removeDirectory(
        cwd: String,
        knownIds: Set<String>,
        beforeRemove: suspend () -> Unit,
        removeRecords: () -> Unit,
    ) = withContext(NonCancellable) {
        val ids = synchronized(processLock) {
            (knownIds + entries.values.filter { it.cwd == cwd || it.cwd.startsWith("$cwd/") }.map { it.id }).toSet().also {
                deletingSessions.addAll(it)
            }
        }
        try {
            beforeRemove()
            val closing = synchronized(processLock) {
                ids.mapNotNull { entries[it] }.map { entry ->
                    entry.jobs.toList().forEach { it.cancel() }
                    (entry.id to entry.session).also { unload(entry) }
                }
            }
            closing.forEach { (sessionId, session) ->
                session?.awaitClosed(sessionId)
                AgentRuntime.awaitAvailable(sessionId)
            }
            synchronized(processLock) {
                removeRecords()
                ids.forEach { entries.remove(it) }
                if (selected?.id in ids) openProject(null)
                updateLifecycle()
            }
        } finally {
            synchronized(processLock) { deletingSessions.removeAll(ids) }
        }
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = repository.state.value
            val project = current.selected
            synchronized(processLock) {
                check(!closed) { "The session is closed." }
                if (selected?.scheduled != 0) {
                    mutableState.value = mutableState.value.copy(error = "The chat has scheduled work in progress.")
                    return@synchronized
                }
                selected?.let {
                    entries.remove(it.id)
                    unload(it)
                }
                selected = null
                repository.clearSession()
                openProject(project?.id)
            }
        }
    }

    internal fun openProject(id: String?) {
        synchronized(processLock) {
            val entry = selectEntry(id)
            ensureLoaded(entry)
            mutableState.value = entry.state
            updateIdle(entry, touched = true)
            updateLifecycle()
        }
    }

    private fun selectEntry(id: String?): Entry = synchronized(processLock) {
        check(!closed) { "The session is closed." }
        val location = repository.select(id)
        val entry = entries.getOrPut(location.id) { Entry(location.id, location.directory, location.cwd) }
        val previous = selected
        selected = entry
        if (previous !== entry && previous != null) updateIdle(previous, touched = true)
        mutableState.value = entry.state
        updateIdle(entry, touched = true)
        updateLifecycle()
        entry
    }

    private fun ensureLoaded(entry: Entry): ConversationSession {
        entry.session?.let {
            if (it.state.value.phase != ChatPhase.Failed) return it
            unload(entry)
        }
        entry.state = entry.state.copy(phase = ChatPhase.Starting, error = null, agentBusy = false)
        val opened = createSession(entry.directory, entry.id, entry.cwd)
        entry.session = opened
        entry.observer = scope.launch {
            opened.state.collect {
                synchronized(processLock) {
                    if (closed || entries[entry.id] !== entry || entry.session !== opened) return@collect
                    val state = opened.state.value
                    entry.state = if (state.phase == ChatPhase.Starting) {
                        entry.state.copy(phase = ChatPhase.Starting, requiresDeviceControlAccess = state.requiresDeviceControlAccess)
                    } else state.copy(sessionId = entry.id)
                    if (state.phase == ChatPhase.Ready && !state.agentBusy) {
                        entry.pendingPrompt?.let { prompt ->
                            if (opened.send(prompt.text, prompt.images)) entry.pendingPrompt = null
                            entry.state = opened.state.value.copy(sessionId = entry.id)
                        }
                        if (entry.pendingHistory) {
                            entry.pendingHistory = false
                            opened.loadOlder()
                            entry.state = opened.state.value.copy(sessionId = entry.id)
                        }
                    } else if (state.phase == ChatPhase.Failed) {
                        entry.pendingPrompt?.let { entry.state = entry.state.copy(rejectedPrompt = it) }
                        entry.pendingPrompt = null
                        entry.pendingHistory = false
                    }
                    if (selected === entry) mutableState.value = entry.state
                    updateIdle(entry)
                    updateLifecycle()
                }
            }
        }
        return opened
    }

    private fun folderEntry(cwd: String): Entry {
        val location = repository.forDirectory(cwd)
        return entries.getOrPut(location.id) { Entry(location.id, location.directory, cwd) }
    }

    internal inner class ScheduledTurn internal constructor(private val entry: Entry) {
        suspend fun open(): ConversationSession {
            val context = currentCoroutineContext()
            return synchronized(processLock) {
                context.ensureActive()
                check(!closed && entry.id !in deletingSessions && entries[entry.id] === entry) { "The session is unavailable." }
                ensureLoaded(entry)
            }
        }

        suspend fun submit(opened: ConversationSession, prompt: String, dispatch: PromptDispatch): Boolean {
            val context = currentCoroutineContext()
            return synchronized(processLock) {
                context.ensureActive()
                check(entry.session === opened && entry.id !in deletingSessions) { "The session is unavailable." }
                val state = opened.state.value
                if (entry.pendingPrompt != null || state.phase != ChatPhase.Ready || state.agentBusy || state.selectingModel || state.loadingHistory) return@synchronized false
                if (!dispatch(entry.id) { opened.send(prompt, origin = com.zoffl.mybot.chat.ConversationOrigin.Scheduled) }) return@synchronized false
                entry.state = opened.state.value.copy(sessionId = entry.id)
                if (selected === entry) mutableState.value = entry.state
                updateLifecycle()
                true
            }
        }

        suspend fun finish(submitted: ConversationSession?) {
            val closing = synchronized(processLock) {
                val interrupted = submitted != null && entry.session === submitted &&
                    (submitted.state.value.phase == ChatPhase.Responding || submitted.state.value.agentBusy)
                if (interrupted) {
                    unload(entry)
                    entry.state = entry.state.copy(phase = ChatPhase.Ready, agentBusy = false,
                        activity = com.zoffl.mybot.chat.PiActivity.Idle, requiresDeviceControlAccess = false)
                    if (selected === entry) mutableState.value = entry.state
                }
                submitted.takeIf { interrupted }
            }
            closing?.awaitClosed(entry.id)
        }
    }

    internal suspend fun <T> withScheduledTurn(cwd: String, action: suspend (ScheduledTurn) -> T): T {
        initialized.await()
        val job = checkNotNull(currentCoroutineContext()[Job])
        val entry = mutex.withLock {
            synchronized(processLock) {
                check(!closed && !backingUp) { "The session is unavailable." }
                folderEntry(cwd).also {
                    check(it.id !in deletingSessions) { "The folder is being deleted." }
                    it.scheduled++
                    it.jobs.add(job)
                    updateIdle(it, touched = true)
                }
            }
        }
        try {
            return entry.turns.withLock { action(ScheduledTurn(entry)) }
        } finally {
            synchronized(processLock) {
                entry.scheduled--
                entry.jobs.remove(job)
                updateIdle(entry, touched = true)
                updateLifecycle()
            }
        }
    }

    private fun idle(entry: Entry): Boolean {
        val state = entry.session?.state?.value ?: return false
        return !uiVisible.value && state.phase in setOf(ChatPhase.Ready, ChatPhase.Failed) &&
            !state.agentBusy && !state.loadingHistory && !state.selectingModel &&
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
        mutableLifecycle.value = when {
            states.any { it.phase == ChatPhase.Responding || it.agentBusy || it.selectingModel || it.loadingHistory } -> ChatPhase.Responding
            states.any { it.phase == ChatPhase.Starting } -> ChatPhase.Starting
            states.any { it.phase == ChatPhase.Ready } -> ChatPhase.Ready
            states.any { it.phase == ChatPhase.Failed } -> ChatPhase.Failed
            else -> mutableState.value.phase
        }
    }

    internal suspend fun <T> whenQuiescent(action: suspend () -> T): T = withContext(Dispatchers.IO) {
        if (!mutex.tryLock()) throw BackupBusyException()
        try {
            synchronized(processLock) {
                check(!closed) { "The session is closed." }
                if (AgentRuntime.hasClosingSessions() || entries.values.any {
                    val state = it.session?.state?.value
                    it.scheduled > 0 || it.pendingPrompt != null || it.pendingHistory || state?.phase == ChatPhase.Starting ||
                        state?.phase == ChatPhase.Responding || state?.agentBusy == true || state?.loadingHistory == true
                }) throw BackupBusyException()
                backingUp = true
            }
            try {
                action()
            } finally {
                synchronized(processLock) { backingUp = false }
            }
        } finally {
            mutex.unlock()
        }
    }

    fun send(prompt: String, images: List<ChatImage> = emptyList()): Boolean = synchronized(processLock) {
        if (backingUp || closed || (prompt.isBlank() && images.isEmpty())) return@synchronized false
        val entry = selected ?: return@synchronized false
        if (entry.id in deletingSessions) return@synchronized false
        if (entry.pendingPrompt != null || entry.scheduled > 0) return@synchronized false
        val opened = ensureLoaded(entry)
        val phase = opened.state.value.phase
        when (phase) {
            ChatPhase.Starting -> entry.pendingPrompt = ChatPrompt(prompt, images.toList())
            ChatPhase.Ready -> if (!opened.send(prompt, images)) return@synchronized false
            else -> return@synchronized false
        }
        entry.state = if (phase == ChatPhase.Starting) entry.state else opened.state.value.copy(sessionId = entry.id)
        mutableState.value = entry.state
        updateIdle(entry, touched = true)
        updateLifecycle()
        true
    }

    suspend fun selectModel(model: com.zoffl.mybot.settings.ModelRef, persist: Boolean = false) {
        val session = synchronized(processLock) {
            check(!backingUp && !closed) { "The session is unavailable." }
            val entry = checkNotNull(selected) { "Open a chat first." }
            check(entry.id !in deletingSessions) { "The session is unavailable." }
            check(entry.scheduled == 0) { "The chat has scheduled work in progress." }
            ensureLoaded(entry).also { updateIdle(entry, touched = true) }
        }
        session.selectModel(model, persist)
    }

    fun loadOlder() = synchronized(processLock) {
        if (backingUp || closed) return@synchronized
        val entry = selected ?: return@synchronized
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
            initialized.completeExceptionally(IllegalStateException("The project session is unavailable."))
            entries.values.flatMap { it.jobs }.forEach { it.cancel() }
            entries.values.forEach(::unload)
            entries.clear()
            scope.cancel()
        }
    }
}
