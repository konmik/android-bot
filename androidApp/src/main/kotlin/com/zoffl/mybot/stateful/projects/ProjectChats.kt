package com.zoffl.mybot.stateful.projects

import android.util.Log
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.projects.StoredProject
import com.zoffl.mybot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.chat.ChatConversationData
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.data
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SessionLocation(val id: String, val cwd: String, val origin: ConversationOrigin)

data class ProjectChatsState(
    val projects: ProjectsState = ProjectsState(),
    val sessions: Map<String, ProjectSessionState> = emptyMap(),
    val chat: ChatState = ChatState.NotStarted(ChatConversationData(cwd = OPEN_CHAT_CWD)),
    val lifecycle: ChatPhase? = null,
    val error: String? = null,
    val closing: Boolean = false,
    val loaded: Boolean = false,
    val operationError: String? = null,
    val loadError: String? = null,
)

private fun projectChatsState(current: ProjectChatsState, registry: ProjectSessionRegistryState): ProjectChatsState {
    val projects = current.projects
    val cwd = if (projects.selectedFolder == null) OPEN_CHAT_CWD else selectedProject(projects)?.let(::projectCwd)
    val chat = cwd?.let { registry.sessions[it]?.chat } ?: ChatState.NotStarted(ChatConversationData(cwd = cwd))
    val activity = when {
        registry.sessions.values.any { it.activity == ChatPhase.Starting } -> ChatPhase.Starting
        registry.sessions.values.any { it.activity == ChatPhase.Responding } -> ChatPhase.Responding
        registry.closing || registry.sessions.values.any { it.activity == ChatPhase.Finishing } -> ChatPhase.Finishing
        else -> null
    }
    return current.copy(
        sessions = registry.sessions,
        chat = chat,
        lifecycle = activity,
        error = current.operationError ?: current.loadError ?: projects.error,
        closing = registry.closing,
    )
}

class ProjectChats(
    private val store: ProjectStore,
    private val lock: ProjectLock,
    private val registry: ProjectSessionRegistry,
    private val schedules: ScheduleTasks,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val gate = Mutex()
    private val selection = Mutex()

    private val stateful: Stateful<ProjectChatsState> = stateful(
        scope = scope,
        initial = projectChatsState(ProjectChatsState(), registry.state.value),
        reduce = { reg -> projectChatsState(this, reg) },
        combined = registry.state,
    )
    val state: StateFlow<ProjectChatsState> = stateful.state
    val rejectedPrompts: Flow<Pair<String, ChatPrompt>> = registry.rejectedPrompts

    private fun updateState(transform: ProjectChatsState.() -> ProjectChatsState) {
        val reg = registry.state.value
        stateful.update { projectChatsState(transform(), reg) }
    }

    suspend fun initialize(): Result<Unit, String> = change { ensureLoadedLocked() }

    suspend fun listProjects(): Result<List<Project>, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        Result.Success(state.value.projects.projects)
    }

    suspend fun hasProject(folder: String): Result<Boolean, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        Result.Success(state.value.projects.projects.any { it.folder == folder })
    }

    suspend fun project(folder: String): Result<Project, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        findProjectLocked(folder)
    }

    suspend fun create(name: String, folder: String): Result<Project, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        val current = state.value.projects
        val stored = store.create(name, folder, current.projects.mapTo(mutableSetOf()) { it.folder }).getOrElse { return@change Result.Failure(it) }
        val project = Project(stored.name, stored.folder)
        when (val saved = saveLocked(current.copy(projects = current.projects + project))) {
            is Result.Success -> Result.Success(project)
            is Result.Failure -> {
                val removed = store.deleteDirectory(project.folder)
                Result.Failure(saved.error + if (removed is Result.Failure) " ${removed.error}" else "")
            }
        }
    }

    suspend fun delete(folder: String): Result<Unit, String> {
        var result: Result<Unit, String> = Result.Failure("Project deletion was cancelled.")
        val job = scope.launch { result = deleteOnScope(folder) }
        job.join()
        return result
    }

    private suspend fun deleteOnScope(folder: String): Result<Unit, String> {
        val project = beginDelete(folder).getOrElse { return Result.Failure(it) }
        var removed = false
        try {
            schedules.deleteForDirectory(projectCwd(project)).getOrElse { return Result.Failure(it) }
            completeDelete(project).getOrElse { return Result.Failure(it) }
            removed = true
            return Result.Success(Unit)
        } finally {
            if (!removed) withContext(NonCancellable) {
                captureResult("Could not restore deleted project.") { registry.cancelDeletion(projectCwd(project)) }
                    .handleFailure { Log.w("ProjectChats", it) }
            }
        }
    }

    private suspend fun beginDelete(folder: String): Result<Project, String> {
        val project = project(folder).getOrElse { return Result.Failure(it) }
        change {
            store.checkProjectDirectory(project.folder).getOrElse { return@change Result.Failure(it) }
            store.checkFolderSessionsWithin(projectCwd(project))
        }.getOrElse { return Result.Failure(it) }
        registry.beginDeletion(projectCwd(project)).getOrElse { return Result.Failure(it) }
        return Result.Success(project)
    }

    private suspend fun completeDelete(project: Project): Result<Unit, String> {
        val cwd = projectCwd(project)
        registry.closeDirectory(cwd).getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        val wasSelected = remove(project).getOrElse { return Result.Failure(it) }
        withContext(NonCancellable) { registry.finishDeletion(cwd) }.getOrElse { return Result.Failure(it) }
        if (wasSelected) restoreSelected().getOrElse { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    suspend fun select(projectFolder: String?): Result<String, String> = selection.withLock {
        registry.activate().getOrElse { setError(it); return@withLock Result.Failure(it) }
        val location = selectLocation(projectFolder).getOrElse { setError(it); return@withLock Result.Failure(it) }
        open(location)
    }

    suspend fun restoreSelected(): Result<String, String> = selection.withLock {
        registry.activate().getOrElse { return@withLock Result.Failure(it) }
        val location = selectedLocation().getOrElse { setError(it); return@withLock Result.Failure(it) }
        open(location)
    }

    suspend fun send(cwd: String, prompt: ChatPrompt): Result<Unit, String> =
        registry.context(cwd).let { res -> when (res) { is Result.Failure -> res; is Result.Success -> res.value.send(prompt) } }

    suspend fun steer(cwd: String, prompt: ChatPrompt): Result<Unit, String> =
        registry.context(cwd).let { res -> when (res) { is Result.Failure -> res; is Result.Success -> res.value.steer(prompt) } }

    suspend fun stop(cwd: String): Result<Unit, String> =
        registry.context(cwd).let { res -> when (res) { is Result.Failure -> res; is Result.Success -> res.value.stop() } }

    suspend fun clear(cwd: String): Result<Unit, String> =
        registry.context(cwd).let { res -> when (res) { is Result.Failure -> res; is Result.Success -> res.value.clear() } }

    suspend fun loadOlder(cwd: String): Result<Unit, String> =
        registry.context(cwd).let { res -> when (res) { is Result.Failure -> res; is Result.Success -> res.value.loadOlder() } }

    suspend fun runScheduledTurn(cwd: String, prompt: String): Result<String?, String> {
        registry.activate().getOrElse { return Result.Failure(it) }
        val location = forDirectory(cwd).getOrElse { return Result.Failure(it) }
        val session = registry.resolve(location).getOrElse { return Result.Failure(it) }
        return session.runScheduledTurn(prompt)
    }

    suspend fun selectedLocation(): Result<SessionLocation, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        val selected = state.value.projects.selectedFolder
            ?.let { findProjectLocked(it).getOrElse { msg -> return@change Result.Failure(msg) } }
        resolveLocationLocked(selected)
    }

    suspend fun forDirectory(cwd: String): Result<SessionLocation, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        if (!cwd.startsWith('/') || '\\' in cwd || cwd.split('/').any { it == "." || it == ".." }) {
            return@change Result.Failure("Invalid conversation folder.")
        }
        val directory = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
        if (directory == OPEN_CHAT_CWD) return@change resolveLocationLocked(null)
        val project = state.value.projects.projects.firstOrNull { directory == projectCwd(it) }
        if (project != null) return@change resolveLocationLocked(project)
        val id = store.ensureSessionIdForCwd(directory).getOrElse { return@change Result.Failure(it) }
        Result.Success(SessionLocation(id, directory, ConversationOrigin.Bot))
    }

    suspend fun providerContext(): Result<ProviderContext, String> {
        val location = selectedLocation().getOrElse { return Result.Failure(it) }
        val model = registry.state.value.sessions[location.cwd]?.chat?.data?.model
        return Result.Success(ProviderContext(location.cwd, model))
    }

    suspend fun unload(): Result<Unit, String> = registry.unloadAll()

    private suspend fun ensureLoadedLocked(): Result<Unit, String> {
        val current = state.value
        if (current.loaded && current.loadError == null) {
            store.ensureOpenChatSessionId().getOrElse { return Result.Failure(it) }
            return Result.Success(Unit)
        }
        return when (val loaded = store.load()) {
            is Result.Failure -> {
                updateState { copy(loaded = true, loadError = loaded.error, projects = ProjectsState(error = loaded.error)) }
                Result.Failure(loaded.error)
            }
            is Result.Success -> {
                val projectsState = ProjectsState(loaded.value.projects.map { Project(it.name, it.folder) }, loaded.value.selectedFolder)
                updateState { copy(loaded = true, loadError = null, projects = projectsState) }
                store.ensureOpenChatSessionId().getOrElse { return Result.Failure(it) }
                Result.Success(Unit)
            }
        }
    }

    private fun findProjectLocked(folder: String): Result<Project, String> =
        state.value.projects.projects.firstOrNull { it.folder == folder }
            ?.let { Result.Success(it) } ?: Result.Failure("Unknown project.")

    private suspend fun <T> change(operation: suspend () -> Result<T, String>): Result<T, String> {
        val reservation = lock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            withContext(dispatchers.io) { gate.withLock { operation() } }
        } finally {
            lock.releaseProjectChange(reservation)
        }
    }

    private suspend fun selectLocation(folder: String?): Result<SessionLocation, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        val current = state.value.projects
        val project = folder?.let { findProjectLocked(it).getOrElse { msg -> return@change Result.Failure(msg) } }
        if (project != null) store.ensureProjectDirectory(project.folder).getOrElse { return@change Result.Failure(it) }
        saveLocked(current.copy(selectedFolder = folder)).getOrElse { return@change Result.Failure(it) }
        resolveLocationLocked(project)
    }

    private suspend fun remove(project: Project): Result<Boolean, String> = change {
        ensureLoadedLocked().getOrElse { return@change Result.Failure(it) }
        val current = state.value.projects
        if (current.projects.none { it.folder == project.folder }) return@change Result.Failure("Unknown project.")
        store.deleteDirectory(project.folder).getOrElse { return@change Result.Failure(it) }
        store.removeFolderSessionIds(projectCwd(project)).getOrElse { return@change Result.Failure(it) }
        val wasSelected = current.selectedFolder == project.folder
        saveLocked(current.copy(
            projects = current.projects.filter { it.folder != project.folder },
            selectedFolder = current.selectedFolder.takeUnless { it == project.folder },
        )).getOrElse { return@change Result.Failure(it) }
        Result.Success(wasSelected)
    }

    private suspend fun open(location: SessionLocation): Result<String, String> {
        val conversation = registry.resolve(location).getOrElse { setError(it); return Result.Failure(it) }
        conversation.open().getOrElse { setError(it); return Result.Failure(it) }
        setError(null)
        return Result.Success(location.cwd)
    }

    private suspend fun resolveLocationLocked(project: Project?): Result<SessionLocation, String> {
        if (project != null) store.ensureProjectDirectory(project.folder).getOrElse { return Result.Failure(it) }
        val cwd = project?.let(::projectCwd) ?: OPEN_CHAT_CWD
        val id = store.ensureSessionIdForCwd(cwd).getOrElse { return Result.Failure(it) }
        return Result.Success(SessionLocation(id, cwd, if (project == null) ConversationOrigin.OpenChat else ConversationOrigin.Bot))
    }

    private suspend fun saveLocked(next: ProjectsState): Result<Unit, String> {
        val stored = StoredProjectsSnapshot(next.projects.map { StoredProject(it.name, it.folder) }, next.selectedFolder)
        store.save(stored).getOrElse { return Result.Failure(it) }
        updateState { copy(projects = next) }
        return Result.Success(Unit)
    }

    private fun setError(message: String?) {
        updateState { copy(operationError = message) }
    }
}
