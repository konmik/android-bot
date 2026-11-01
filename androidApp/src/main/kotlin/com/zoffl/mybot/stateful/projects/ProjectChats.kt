package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class ProjectChatsState(
    val chat: ChatState = ChatState(phase = ChatPhase.NotStarted),
    val projects: ProjectsState = ProjectsState(),
    val lifecycle: ChatPhase = ChatPhase.NotStarted,
)

private data class ProjectChatSelection(val id: String? = null, val error: String? = null)

private fun projectChatsState(selection: ProjectChatSelection, projects: ProjectsState, sessions: List<ProjectSessionState>): ProjectChatsState {
    val chat = sessions.firstOrNull { it.chat.sessionId == selection.id }?.chat
        ?: ChatState(phase = if (selection.error == null) ChatPhase.NotStarted else ChatPhase.Failed, error = selection.error)
    val phases = sessions.mapNotNull { it.activity }
    val lifecycle = listOf(ChatPhase.Responding, ChatPhase.Starting, ChatPhase.Ready, ChatPhase.Failed).firstOrNull { it in phases } ?: chat.phase
    return ProjectChatsState(chat, projects, lifecycle)
}

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectChats(
    private val repository: ProjectRepository,
    private val reservations: AgentRuntimeReservations,
    private val registry: ProjectSessionRegistry,
    private val retainRuntime: RuntimeRetention,
    private val dispatcher: CoroutineDispatcher,
) : ChatProjects {
    private enum class Mode { Active, BackingUp, Closed }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val projectChanges = Mutex()
    private var mode = Mode.Active
    private val deleting = mutableSetOf<String>()
    private val selection = MutableStateFlow(ProjectChatSelection())
    private val visible = MutableStateFlow(false)
    private val initialized = CompletableDeferred<Result<Unit, String>>()
    private val sessionStates = registry.state.flatMapLatest { membership ->
        val sessions = membership.ids.mapNotNull { id ->
            when (val found = registry.context(id)) {
                is Result.Success -> found.value
                is Result.Failure -> null
            }
        }
        if (sessions.isEmpty()) flowOf(emptyList()) else combine(sessions.map { it.state }) { it.toList() }
    }
    override val state = combine(selection, repository.state, sessionStates, ::projectChatsState)
        .stateIn(scope, SharingStarted.Eagerly, projectChatsState(selection.value, repository.state.value, registry.sessions().map { it.state.value }))

    init {
        scope.launch {
            val result = projectChanges.withLock { gate.withLock { selectEntry(repository.state.value.selectedId, open = false) } }
            initialized.complete(result)
            if (result is Result.Failure) publishFailure(result.error)
        }
        scope.launch {
            visible.collectLatest { shown ->
                if (shown) {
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

    private suspend fun publishFailure(message: String): Unit = gate.withLock {
        if (mode == Mode.Closed) return@withLock
        selection.value = selection.value.copy(error = message)
        selection.value.id?.let { registry.context(it).getOrElse { return@let }.fail(message) }
    }

    suspend fun providerContext(): Result<ProviderContext, String> {
        initialized.await().getOrElse { return Result.Failure(it) }
        return gate.withLock {
            if (mode == Mode.Closed) return@withLock Result.Failure("The project session is unavailable.")
            val id = selection.value.id ?: return@withLock Result.Failure("The project session is unavailable.")
            val session = registry.context(id).getOrElse { return@withLock Result.Failure(it) }
            Result.Success(session.providerContext())
        }
    }

    suspend fun setUiVisible(shown: Boolean) = gate.withLock {
        withContext(NonCancellable) {
            if (mode == Mode.Closed || visible.value == shown) return@withContext
            visible.value = shown
            for (session in registry.sessions()) session.setUiVisible(shown, session.state.value.id == selection.value.id)
        }
    }

    suspend fun <T> changeProjects(action: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatcher) {
        projectChanges.withLock {
            if (gate.withLock { mode == Mode.Closed }) return@withLock Result.Failure("The session is closed.")
            action()
        }
    }

    override suspend fun select(projectId: String?): Result<Unit, String> = changeProjects {
        gate.withLock { selectEntry(projectId, open = true) }.getOrElse { return@changeProjects Result.Failure(it) }
        awaitSelection()
        Result.Success(Unit)
    }

    private suspend fun selectEntry(id: String?, open: Boolean): Result<Unit, String> {
        if (mode == Mode.Closed) return Result.Failure("The session is closed.")
        val location = repository.select(id).getOrElse { return Result.Failure(it) }
        val entry = registry.resolve(location).getOrElse { return Result.Failure(it) }
        selection.value = ProjectChatSelection(location.id)
        entry.setUiVisible(visible.value)
        if (open) entry.open().handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private suspend fun awaitSelection() {
        val selected = selection.value.id
        val project = repository.state.value.selectedId
        state.first { it.chat.sessionId == selected && it.projects.selectedId == project }
    }

    override suspend fun clear(): Result<Unit, String> = withContext(dispatcher) {
        projectChanges.withLock {
            val result = withContext(NonCancellable) { gate.withLock {
                if (mode == Mode.Closed) return@withLock Result.Failure("The session is closed.")
                val id = selection.value.id
                val entry = id?.let { registry.context(it).getOrElse { return@let null } }
                if (entry?.beginClear() != true) {
                    entry?.showError("The chat has scheduled work in progress.")
                    return@withLock Result.Failure("The chat has scheduled work in progress.")
                }
                try {
                    val project = repository.state.value.selectedId
                    repository.clearSession().getOrElse { return@withLock Result.Failure(it) }
                    if (id != null) registry.remove(setOf(id))
                    selection.value = ProjectChatSelection()
                    selectEntry(project, open = true)
                } finally { entry.restore() }
            } }
            if (result is Result.Success) awaitSelection()
            result
        }
    }

    @IgnorableReturnValue
    suspend fun send(prompt: String, images: List<ChatImage> = emptyList()): Boolean = gate.withLock {
        val id = selection.value.id ?: return@withLock false
        sendSelected(id, prompt, images)
    }

    @IgnorableReturnValue
    suspend fun send(id: String, prompt: String, images: List<ChatImage> = emptyList()): Boolean = gate.withLock { sendSelected(id, prompt, images) }

    private suspend fun sendSelected(id: String, prompt: String, images: List<ChatImage>): Boolean {
        if (mode != Mode.Active || selection.value.id != id || id in deleting) return false
        return registry.context(id).getOrElse { return false }.send(prompt, images)
    }

    suspend fun loadOlder(): Unit = gate.withLock { selection.value.id?.let { loadSelected(it) } }

    suspend fun loadOlder(id: String) = gate.withLock { loadSelected(id) }

    private suspend fun loadSelected(id: String) {
        if (mode != Mode.Active || selection.value.id != id || id in deleting) return
        registry.context(id).getOrElse { return }.loadOlder()
    }

    suspend fun <T> withScheduledTurn(cwd: String, action: suspend (ProjectSession.ScheduledTurn) -> Result<T, String>): Result<T, String> {
        initialized.await().getOrElse { return Result.Failure(it) }
        val job = currentCoroutineContext()[Job] ?: return Result.Failure("The scheduled job is unavailable.")
        val entry = projectChanges.withLock {
            gate.withLock {
                if (mode == Mode.Closed) return@withLock Result.Failure("The session is unavailable.")
                val location = repository.forDirectory(cwd).getOrElse { return@withLock Result.Failure(it) }
                if (location.id in deleting) return@withLock Result.Failure("The folder is being deleted.")
                val session = registry.resolve(location).getOrElse { return@withLock Result.Failure(it) }
                session.setUiVisible(visible.value)
                session.acquireScheduled(job).map { session }
            }
        }.getOrElse { return Result.Failure(it) }
        try { return entry.withScheduledTurn(action) }
        finally { entry.releaseScheduled(job) }
    }

    suspend fun removeDirectory(cwd: String, knownIds: Set<String>, beforeRemove: suspend () -> Result<Unit, String>, removeRecords: () -> Result<Unit, String>): Result<Unit, String> = withContext(NonCancellable) {
        val sessions = gate.withLock {
            val matching = registry.sessions().filter { it.state.value.id in knownIds || it.state.value.cwd == cwd || it.state.value.cwd.startsWith("$cwd/") }
            deleting.addAll(knownIds + matching.map { it.state.value.id })
            matching.forEach { it.markDeleting() }
            matching
        }
        val ids = knownIds + sessions.map { it.state.value.id }
        try {
            beforeRemove().getOrElse { return@withContext Result.Failure(it) }
            val closing = sessions.map { it to it.unloadForDeletion() }
            for ((entry, opened) in closing) {
                opened?.awaitClosed(entry.state.value.id)?.getOrElse { return@withContext Result.Failure(it) }
                reservations.awaitAvailable(entry.state.value.id).getOrElse { return@withContext Result.Failure(it) }
            }
            gate.withLock {
                removeRecords().getOrElse { return@withLock Result.Failure(it) }
                registry.remove(ids.toSet())
                if (selection.value.id in ids) selectEntry(null, open = true).getOrElse { return@withLock Result.Failure(it) }
                Result.Success(Unit)
            }
        } finally {
            gate.withLock {
                deleting.removeAll(ids.toSet())
                sessions.forEach { it.restore() }
            }
        }
    }

    suspend fun <T> whenQuiescent(action: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatcher) {
        val message = "Actions are running. Wait until they finish before backing up."
        if (!projectChanges.tryLock()) return@withContext Result.Failure(message)
        val protected = mutableListOf<ProjectSession>()
        try {
            gate.withLock {
                if (mode == Mode.Closed) return@withLock Result.Failure("The session is closed.")
                if (reservations.hasClosingSessions()) return@withLock Result.Failure(message)
                for (entry in registry.sessions()) {
                    if (!entry.prepareBackup()) return@withLock Result.Failure(message)
                    protected.add(entry)
                }
                mode = Mode.BackingUp
                Result.Success(Unit)
            }.getOrElse { return@withContext Result.Failure(it) }
            action()
        } finally {
            withContext(NonCancellable) {
                gate.withLock {
                    if (mode == Mode.BackingUp) mode = Mode.Active
                    protected.forEach { it.finishBackup() }
                }
            }
            projectChanges.unlock()
        }
    }

    suspend fun close() = withContext(NonCancellable) {
        gate.withLock {
            if (mode == Mode.Closed) return@withLock
            mode = Mode.Closed
            initialized.complete(Result.Failure("The project session is unavailable."))
            registry.remove(registry.sessions().map { it.state.value.id }.toSet())
            scope.cancel()
        }
    }
}
