package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.settings.ProviderContext
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.stateful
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
    val cwd = selectedChatCwd(current.projects)
    return current.copy(
        sessions = registry.sessions,
        chat = selectedChatState(cwd, registry),
        lifecycle = aggregateSessionActivity(registry),
        error = currentChatError(current),
        closing = registry.closing,
    )
}

private fun selectedChatCwd(projects: ProjectsState): String? {
    if (projects.selectedFolder == null) return OPEN_CHAT_CWD
    val selected = selectedProject(projects)
    return if (selected != null) projectCwd(selected) else null
}

private fun selectedChatState(cwd: String?, registry: ProjectSessionRegistryState): ChatState {
    val session = if (cwd != null) registry.sessions[cwd] else null
    return if (session != null) session.chat else ChatState.NotStarted(ChatConversationData(cwd = cwd))
}

private fun hasSessionActivity(registry: ProjectSessionRegistryState, phase: ChatPhase): Boolean {
    for (session in registry.sessions.values) {
        if (session.activity == phase) return true
    }
    return false
}

private fun isRegistryFinishing(registry: ProjectSessionRegistryState): Boolean =
    registry.closing || hasSessionActivity(registry, ChatPhase.Finishing)

private fun aggregateSessionActivity(registry: ProjectSessionRegistryState): ChatPhase? = when {
    hasSessionActivity(registry, ChatPhase.Starting) -> ChatPhase.Starting
    hasSessionActivity(registry, ChatPhase.Responding) -> ChatPhase.Responding
    isRegistryFinishing(registry) -> ChatPhase.Finishing
    else -> null
}

private fun currentChatError(current: ProjectChatsState): String? =
    current.operationError ?: current.loadError ?: current.projects.error

private fun isValidConversationCwd(cwd: String): Boolean =
    cwd.startsWith('/') && '\\' !in cwd && !hasRelativePathSegment(cwd)

private fun hasRelativePathSegment(cwd: String): Boolean {
    for (segment in cwd.split('/')) {
        if (segment == "." || segment == "..") return true
    }
    return false
}

private fun normalizeConversationCwd(cwd: String): String {
    val parts = mutableListOf<String>()
    for (segment in cwd.split('/')) {
        if (segment.isNotEmpty()) parts.add(segment)
    }
    return "/" + parts.joinToString("/")
}

private fun existingFolders(projects: ProjectsState): Set<String> {
    val folders = mutableSetOf<String>()
    for (project in projects.projects) folders.add(project.folder)
    return folders
}

private fun containsProject(projects: List<Project>, folder: String): Boolean {
    for (item in projects) {
        if (item.folder == folder) return true
    }
    return false
}

private fun projectsWithout(projects: List<Project>, folder: String): List<Project> {
    val remaining = mutableListOf<Project>()
    for (item in projects) {
        if (item.folder != folder) remaining.add(item)
    }
    return remaining
}

private fun stateWithoutProject(current: ProjectsState, folder: String): ProjectsState {
    val nextSelected = if (current.selectedFolder == folder) null else current.selectedFolder
    return current.copy(projects = projectsWithout(current.projects, folder), selectedFolder = nextSelected)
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

    suspend fun create(name: String, folder: String): Result<Project, String> =
        changeLoaded { createProjectLocked(name, folder) }

    private suspend fun createProjectLocked(name: String, folder: String): Result<Project, String> {
        val current = state.value.projects
        return when (val stored = store.create(name, folder, existingFolders(current))) {
            is Result.Failure -> stored
            is Result.Success -> persistCreatedProject(current, stored.value)
        }
    }

    private suspend fun persistCreatedProject(current: ProjectsState, stored: StoredProject): Result<Project, String> {
        val project = Project(stored.name, stored.folder)
        return when (val saved = saveLocked(current.copy(projects = current.projects + project))) {
            is Result.Success -> Result.Success(project)
            is Result.Failure -> rollbackCreatedProject(project, saved.error)
        }
    }

    private suspend fun rollbackCreatedProject(project: Project, saveError: String): Result<Project, String> {
        val removed = store.deleteDirectory(project.folder)
        val suffix = if (removed is Result.Failure) " ${removed.error}" else ""
        return Result.Failure(saveError + suffix)
    }

    suspend fun delete(folder: String): Result<Unit, String> {
        var result: Result<Unit, String> = Result.Failure("Project deletion was cancelled.")
        val job = scope.launch { result = deleteOnScope(folder) }
        job.join()
        return result
    }

    private suspend fun deleteOnScope(folder: String): Result<Unit, String> {
        val started = beginDelete(folder)
        if (started is Result.Failure) return started
        return executeReservedDelete((started as Result.Success).value)
    }

    private suspend fun executeReservedDelete(project: Project): Result<Unit, String> {
        var result: Result<Unit, String>? = null
        try {
            result = deleteProjectResources(project)
            return result
        } finally {
            cancelDeletionIfNotSucceeded(project, result)
        }
    }

    private suspend fun deleteProjectResources(project: Project): Result<Unit, String> {
        val deletedSchedules = schedules.deleteForDirectory(projectCwd(project))
        if (deletedSchedules is Result.Failure) return deletedSchedules
        return completeDelete(project)
    }

    private suspend fun cancelDeletionIfNotSucceeded(project: Project, result: Result<Unit, String>?) {
        if (result !is Result.Success) cancelDeletionNonCancellable(project)
    }

    private suspend fun cancelDeletionNonCancellable(project: Project) {
        withContext(NonCancellable) {
            val restored = captureResult("Could not restore deleted project.") {
                registry.cancelDeletion(projectCwd(project))
            }
            logRestorationFailure(restored)
        }
    }

    private fun logRestorationFailure(result: Result<Unit, String>) {
        if (result is Result.Failure) log { result.error }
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

    private suspend fun withContextSession(
        cwd: String,
        action: suspend (ProjectSession) -> Result<Unit, String>,
    ): Result<Unit, String> {
        val result = registry.context(cwd)
        if (result is Result.Failure) return result
        return action((result as Result.Success).value)
    }

    suspend fun send(cwd: String, prompt: ChatPrompt): Result<Unit, String> =
        withContextSession(cwd) { it.send(prompt) }

    suspend fun steer(cwd: String, prompt: ChatPrompt): Result<Unit, String> =
        withContextSession(cwd) { it.steer(prompt) }

    suspend fun stop(cwd: String): Result<Unit, String> =
        withContextSession(cwd) { it.stop() }

    suspend fun clear(cwd: String): Result<Unit, String> =
        withContextSession(cwd) { it.clear() }

    suspend fun loadOlder(cwd: String): Result<Unit, String> =
        withContextSession(cwd) { it.loadOlder() }

    suspend fun runScheduledTurn(cwd: String, prompt: String): Result<String?, String> {
        registry.activate().getOrElse { return Result.Failure(it) }
        val location = forDirectory(cwd).getOrElse { return Result.Failure(it) }
        val session = registry.resolve(location).getOrElse { return Result.Failure(it) }
        return session.runScheduledTurn(prompt)
    }

    suspend fun selectedLocation(): Result<SessionLocation, String> =
        changeLoaded { selectedLocationLocked() }

    private suspend fun selectedLocationLocked(): Result<SessionLocation, String> {
        val folder = state.value.projects.selectedFolder ?: return resolveLocationLocked(null)
        return when (val found = findProjectLocked(folder)) {
            is Result.Failure -> found
            is Result.Success -> resolveLocationLocked(found.value)
        }
    }

    suspend fun forDirectory(cwd: String): Result<SessionLocation, String> =
        changeLoaded { forDirectoryLocked(cwd) }

    private suspend fun forDirectoryLocked(cwd: String): Result<SessionLocation, String> {
        if (!isValidConversationCwd(cwd)) return Result.Failure("Invalid conversation folder.")
        return resolveNormalizedDirectoryLocked(normalizeConversationCwd(cwd))
    }

    private suspend fun resolveNormalizedDirectoryLocked(directory: String): Result<SessionLocation, String> {
        if (directory == OPEN_CHAT_CWD) return resolveLocationLocked(null)
        val project = findProjectByCwd(directory)
        return if (project != null) resolveLocationLocked(project) else resolveBotLocationLocked(directory)
    }

    private fun findProjectByCwd(directory: String): Project? {
        for (project in state.value.projects.projects) {
            if (directory == projectCwd(project)) return project
        }
        return null
    }

    private suspend fun resolveBotLocationLocked(directory: String): Result<SessionLocation, String> =
        when (val id = store.ensureSessionIdForCwd(directory)) {
            is Result.Failure -> id
            is Result.Success -> Result.Success(SessionLocation(id.value, directory, ConversationOrigin.Bot))
        }

    suspend fun providerContext(): Result<ProviderContext, String> {
        val location = selectedLocation().getOrElse { return Result.Failure(it) }
        val model = registry.state.value.sessions[location.cwd]?.chat?.data?.model
        return Result.Success(ProviderContext(location.cwd, model))
    }

    suspend fun unload(): Result<Unit, String> = registry.unloadAll()

    fun setChatOpen(cwd: String, ownerId: String, open: Boolean) = registry.setViewerOpen(cwd, ownerId, open)

    private suspend fun ensureLoadedLocked(): Result<Unit, String> {
        val current = state.value
        if (current.loaded && current.loadError == null) {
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

    private suspend fun <T> changeLoaded(operation: suspend () -> Result<T, String>): Result<T, String> =
        change { runAfterLoad(operation) }

    private suspend fun <T> runAfterLoad(operation: suspend () -> Result<T, String>): Result<T, String> =
        when (val loaded = ensureLoadedLocked()) {
            is Result.Failure -> loaded
            is Result.Success -> operation()
        }

    private suspend fun selectLocation(folder: String?): Result<SessionLocation, String> =
        changeLoaded { selectLocationLocked(folder) }

    private suspend fun selectLocationLocked(folder: String?): Result<SessionLocation, String> {
        if (folder == null) return persistSelectedLocationLocked(null, null)
        return when (val found = findProjectLocked(folder)) {
            is Result.Failure -> found
            is Result.Success -> ensureAndPersistSelectedLocked(folder, found.value)
        }
    }

    private suspend fun ensureAndPersistSelectedLocked(folder: String, project: Project): Result<SessionLocation, String> =
        when (val ensured = store.ensureProjectDirectory(project.folder)) {
            is Result.Failure -> ensured
            is Result.Success -> persistSelectedLocationLocked(folder, project)
        }

    private suspend fun persistSelectedLocationLocked(folder: String?, project: Project?): Result<SessionLocation, String> {
        val current = state.value.projects
        return when (val saved = saveLocked(current.copy(selectedFolder = folder))) {
            is Result.Failure -> saved
            is Result.Success -> resolveLocationLocked(project)
        }
    }

    private suspend fun remove(project: Project): Result<Boolean, String> =
        changeLoaded { removeProjectLocked(project) }

    private suspend fun removeProjectLocked(project: Project): Result<Boolean, String> {
        val current = state.value.projects
        if (!containsProject(current.projects, project.folder)) return Result.Failure("Unknown project.")
        return deleteProjectDirectoryLocked(current, project)
    }

    private suspend fun deleteProjectDirectoryLocked(current: ProjectsState, project: Project): Result<Boolean, String> =
        when (val deleted = store.deleteDirectory(project.folder)) {
            is Result.Failure -> deleted
            is Result.Success -> removeProjectSessionsLocked(current, project)
        }

    private suspend fun removeProjectSessionsLocked(current: ProjectsState, project: Project): Result<Boolean, String> =
        when (val removed = store.removeFolderSessionIds(projectCwd(project))) {
            is Result.Failure -> removed
            is Result.Success -> saveRemovedProjectLocked(current, project)
        }

    private suspend fun saveRemovedProjectLocked(current: ProjectsState, project: Project): Result<Boolean, String> {
        val wasSelected = current.selectedFolder == project.folder
        val nextState = stateWithoutProject(current, project.folder)
        return when (val saved = saveLocked(nextState)) {
            is Result.Failure -> saved
            is Result.Success -> Result.Success(wasSelected)
        }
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
