package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.schedule.PromptDispatch
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.milliseconds
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatConversation
import com.zoffl.mybot.util.map
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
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
    private val repository: StoredProjectRepository,
    private val host: AgentHostGateway,
    private val registry: ProjectSessionRegistry,
    private val dispatcher: CoroutineDispatcher,
) {
    private enum class Mode { Active, BackingUp, Closed }
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val projectChanges = Mutex()
    private var mode = Mode.Active
    private val deleting = mutableSetOf<String>()
    private val selection = MutableStateFlow(ProjectChatSelection())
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
    val state = combine(selection, repository.state, sessionStates, ::projectChatsState)
        .stateIn(scope, SharingStarted.Eagerly, projectChatsState(selection.value, repository.state.value, registry.sessions().map { it.state.value }))

    init {
        scope.launch {
            val result = projectChanges.withLock { gate.withLock { selectEntry(repository.state.value.selectedId, open = false) } }
            initialized.complete(result)
            if (result is Result.Failure) publishFailure(result.error)
        }
    }

    private suspend fun publishFailure(message: String): Unit = gate.withLock {
        if (mode == Mode.Closed) return@withLock
        selection.value = selection.value.copy(error = message)
        selection.value.id?.let { registry.context(it).getOrElse { return@let }.fail(message) }
    }

    fun context(id: String): Result<ChatConversation, String> = registry.context(id).map { session ->
        ChatConversation(this, id, session)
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

    suspend fun <T> changeProjects(action: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatcher) {
        projectChanges.withLock {
            if (gate.withLock { mode == Mode.Closed }) return@withLock Result.Failure("The session is closed.")
            action()
        }
    }

    suspend fun select(projectId: String?): Result<Unit, String> = changeProjects {
        gate.withLock { selectEntry(projectId, open = true) }.getOrElse { return@changeProjects Result.Failure(it) }
        awaitSelection()
        Result.Success(Unit)
    }

    private suspend fun selectEntry(id: String?, open: Boolean): Result<Unit, String> {
        if (mode == Mode.Closed) return Result.Failure("The session is closed.")
        val location = repository.select(id).getOrElse { return Result.Failure(it) }
        val entry = registry.resolve(location).getOrElse { return Result.Failure(it) }
        selection.value = ProjectChatSelection(location.id)
        if (open) entry.open().handleFailure { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private suspend fun awaitSelection() {
        val selected = selection.value.id
        val project = repository.state.value.selectedId
        state.first { it.chat.sessionId == selected && it.projects.selectedId == project }
    }

    suspend fun send(prompt: String, images: List<ChatImage> = emptyList()): Boolean = gate.withLock {
        val id = selection.value.id ?: return@withLock false
        sendSelected(id, prompt, images)
    }

    suspend fun send(id: String, prompt: String, images: List<ChatImage> = emptyList()): Boolean = gate.withLock { sendSelected(id, prompt, images) }

    private suspend fun sendSelected(id: String, prompt: String, images: List<ChatImage>): Boolean {
        if (mode != Mode.Active || selection.value.id != id || id in deleting) return false
        return registry.context(id).getOrElse { return false }.send(prompt, images)
    }

    suspend fun steer(id: String, prompt: String, images: List<ChatImage>): Boolean = gate.withLock {
        if (mode != Mode.Active || selection.value.id != id || id in deleting) return@withLock false
        registry.context(id).getOrElse { return@withLock false }.steer(prompt, images)
    }

    suspend fun control(id: String, action: ChatControl): Boolean {
        val target = gate.withLock {
            if (mode != Mode.Active || selection.value.id != id || id in deleting) return@withLock null
            registry.context(id).getOrElse { null }
        } ?: return false
        return target.control(action)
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
                session.acquireScheduled(job).map { session }
            }
        }.getOrElse { return Result.Failure(it) }
        try {
            return entry.withScheduledTurn {
                entry.awaitIdle()
                currentCoroutineContext().ensureActive()
                val fresh = projectChanges.withLock {
                    gate.withLock {
                        if (mode == Mode.Closed) return@withLock Result.Failure("The session is unavailable.")
                        if (entry.state.value.id in deleting) return@withLock Result.Failure("The folder is being deleted.")
                        val location = repository.forScheduledDirectory(cwd).getOrElse { return@withLock Result.Failure(it) }
                        val session = registry.resolve(location).getOrElse { return@withLock Result.Failure(it) }
                        session.acquireScheduled(job).map { session }
                    }
                }.getOrElse { return@withScheduledTurn Result.Failure(it) }
                try { fresh.withScheduledTurn(action) }
                finally { fresh.releaseScheduled(job) }
            }
        }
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
            }
            val storageClaim = host.protectStorage(ids.toSet()).getOrElse { return@withContext Result.Failure(it) }
            try {
                gate.withLock {
                    removeRecords().getOrElse { return@withLock Result.Failure(it) }
                    registry.remove(ids.toSet())
                    if (selection.value.id in ids) selectEntry(null, open = true).getOrElse { return@withLock Result.Failure(it) }
                    Result.Success(Unit)
                }
            } finally { host.releaseStorage(storageClaim) }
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
                host.prepareBackup().getOrElse { return@withLock Result.Failure(it) }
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

    suspend fun unload(): Result<Unit, String> = withContext(NonCancellable) {
        gate.withLock {
            for (entry in registry.sessions()) entry.unload().getOrElse { return@withLock Result.Failure(it) }
            Result.Success(Unit)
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

    suspend fun runScheduledPrompt(cwd: String, prompt: String, dispatch: PromptDispatch): Result<String?, String> {
        if (prompt.isBlank()) return Result.Failure("Enter a prompt.")
        if (!cwd.startsWith('/') || '\\' in cwd || cwd.split('/').any { it == "." || it == ".." }) return Result.Failure("Invalid folder path.")
        val normalizedCwd = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
        return withScheduledTurn(normalizedCwd) { turn ->
            var submitted = false
            try {
                currentCoroutineContext().ensureActive()
                val opened = turn.open().getOrElse { return@withScheduledTurn Result.Failure(it) }
                while (!submitted) {
                    val ready = opened.state.first { it.chat.phase == ChatPhase.Failed ||
                        (it.chat.phase == ChatPhase.Ready && !it.chat.agentBusy && !it.chat.loadingHistory) }.chat
                    if (ready.phase == ChatPhase.Failed) return@withScheduledTurn Result.Failure(ready.error!!)
                    currentCoroutineContext().ensureActive()
                    if (turn.submit(opened, prompt, dispatch).getOrElse { return@withScheduledTurn Result.Failure(it) }) submitted = true
                    else delay(1.milliseconds)
                }
                val done = opened.state.first { it.chat.phase == ChatPhase.Failed || (it.chat.phase == ChatPhase.Ready && !it.chat.agentBusy) }.chat
                done.error?.let { return@withScheduledTurn Result.Failure(it) }
                Result.Success(done.messages.lastOrNull()?.text?.takeLast(16384))
            } finally {
                turn.finish()
            }
        }
    }
}
