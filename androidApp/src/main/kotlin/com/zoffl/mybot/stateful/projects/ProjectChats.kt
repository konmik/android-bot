package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.settings.ProviderContext
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SessionLocation(val id: String, val cwd: String, val origin: ConversationOrigin)

data class ProjectChatsState(
    val projects: ProjectsState,
    val chat: ChatState,
    val lifecycle: ChatPhase? = null,
    val error: String? = null,
    val closing: Boolean = false,
)

private data class ProjectChatsLocalState(
    val projects: ProjectsState,
    val error: String? = null,
)

private fun projectChatsState(local: ProjectChatsLocalState, registry: ProjectSessionRegistryState): ProjectChatsState {
    val projects = local.projects
    val cwd = if (projects.selectedFolder == null) OPEN_CHAT_CWD else projects.selected?.cwd
    val chat = cwd?.let { registry.sessions[it]?.chat } ?: ChatState(phase = ChatPhase.NotStarted, cwd = cwd)
    val activity = when {
        registry.sessions.values.any { it.activity == ChatPhase.Starting } -> ChatPhase.Starting
        registry.sessions.values.any { it.activity == ChatPhase.Responding } -> ChatPhase.Responding
        registry.closing || registry.sessions.values.any { it.activity == ChatPhase.Finishing } -> ChatPhase.Finishing
        else -> null
    }
    return ProjectChatsState(projects, chat, activity, local.error ?: projects.error, registry.closing)
}

class ProjectChats(
    private val store: ProjectStore,
    private val lock: ProjectLock,
    private val registry: ProjectSessionRegistry,
    private val dispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val selection = Mutex()
    private val loaded = store.load()
    private val local = MutableStateFlow(ProjectChatsLocalState(when (val result = loaded) {
        is Result.Success -> result.value
        is Result.Failure -> ProjectsState(error = result.error)
    }))
    val state = combine(local, registry.state, ::projectChatsState)
        .stateIn(scope, SharingStarted.Eagerly, projectChatsState(local.value, registry.state.value))

    fun context(cwd: String): Result<ProjectSession, String> = registry.context(cwd)

    fun project(folder: String): Result<Project, String> {
        if (loaded is Result.Failure) return loaded
        return local.value.projects.projects.firstOrNull { it.folder == folder }?.let { Result.Success(it) }
            ?: Result.Failure("Unknown project.")
    }

    suspend fun create(name: String, folder: String): Result<Project, String> = change {
        initialized().getOrElse { return@change Result.Failure(it) }
        val current = local.value.projects
        val project = store.create(name, folder, current).getOrElse { return@change Result.Failure(it) }
        when (val saved = save(current.copy(projects = current.projects + project))) {
            is Result.Success -> Result.Success(project)
            is Result.Failure -> {
                val removed = store.deleteDirectory(project)
                Result.Failure(saved.error + if (removed is Result.Failure) " ${removed.error}" else "")
            }
        }
    }

    suspend fun beginDelete(folder: String): Result<Project, String> {
        val project = project(folder).getOrElse { return Result.Failure(it) }
        change {
            store.checkedDirectory(project).getOrElse { return@change Result.Failure(it) }
            store.folderSessionIdsWithin(project.cwd)
        }.getOrElse { return Result.Failure(it) }
        registry.beginDeletion(project.cwd).getOrElse { return Result.Failure(it) }
        return Result.Success(project)
    }

    suspend fun completeDelete(project: Project): Result<Unit, String> {
        registry.closeDirectory(project.cwd).getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        val wasSelected = withContext(NonCancellable) {
            val selected = remove(project).getOrElse { return@withContext Result.Failure(it) }
            registry.finishDeletion(project.cwd).getOrElse { return@withContext Result.Failure(it) }
            Result.Success(selected)
        }.getOrElse { return Result.Failure(it) }
        if (wasSelected) restoreSelected().getOrElse { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    suspend fun cancelDelete(project: Project) = registry.cancelDeletion(project.cwd)

    suspend fun select(projectFolder: String?): Result<String, String> = selection.withLock {
        val location = selectLocation(projectFolder).getOrElse { setError(it); return@withLock Result.Failure(it) }
        open(location)
    }

    suspend fun restoreSelected(): Result<String, String> = selection.withLock {
        registry.activate().getOrElse { return@withLock Result.Failure(it) }
        val location = selectedLocation().getOrElse { setError(it); return@withLock Result.Failure(it) }
        open(location)
    }

    suspend fun selectedLocation(): Result<SessionLocation, String> = change {
        initialized().getOrElse { return@change Result.Failure(it) }
        val selected = local.value.projects.selectedFolder?.let { project(it).getOrElse { message -> return@change Result.Failure(message) } }
        assign(selected)
    }

    suspend fun forDirectory(cwd: String): Result<SessionLocation, String> = change {
        initialized().getOrElse { return@change Result.Failure(it) }
        if (!cwd.startsWith('/') || '\\' in cwd || cwd.split('/').any { it == "." || it == ".." }) {
            return@change Result.Failure("Invalid conversation folder.")
        }
        val directory = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
        if (directory == OPEN_CHAT_CWD) return@change location(null)
        val project = local.value.projects.projects.firstOrNull { directory == it.cwd }
        if (project != null) return@change assign(project)
        Result.Success(SessionLocation(store.ensureFolderSessionId(directory).getOrElse { return@change Result.Failure(it) }, directory, ConversationOrigin.Bot))
    }

    suspend fun providerContext(): Result<ProviderContext, String> {
        val location = selectedLocation().getOrElse { return Result.Failure(it) }
        val model = registry.context(location.cwd).getOrElse { null }?.state?.value?.chat?.model
        return Result.Success(ProviderContext(location.id, location.cwd, model))
    }

    suspend fun unload(): Result<Unit, String> = registry.unloadAll()

    private fun initialized(): Result<Unit, String> {
        if (loaded is Result.Failure) return loaded
        store.ensureChatSessionId().getOrElse { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private suspend fun <T> change(operation: suspend () -> Result<T, String>): Result<T, String> {
        val reservation = lock.reserveProjectChange().getOrElse { return Result.Failure(it) }
        return try {
            withContext(dispatcher) { gate.withLock { operation() } }
        } finally {
            lock.releaseProjectChange(reservation)
        }
    }

    private suspend fun selectLocation(folder: String?): Result<SessionLocation, String> = change {
        initialized().getOrElse { return@change Result.Failure(it) }
        val current = local.value.projects
        val assigned = folder?.let { project(it).getOrElse { message -> return@change Result.Failure(message) } }
            ?.let { it.copy(sessionId = it.sessionId ?: UUID.randomUUID().toString()) }
        if (assigned != null) store.directory(assigned).getOrElse { return@change Result.Failure(it) }
        save(current.copy(selectedFolder = folder, projects = current.projects.map { if (it.folder == folder && assigned != null) assigned else it }))
            .getOrElse { return@change Result.Failure(it) }
        location(assigned)
    }

    private suspend fun remove(project: Project): Result<Boolean, String> = change {
        initialized().getOrElse { return@change Result.Failure(it) }
        if (local.value.projects.projects.none { it.folder == project.folder }) return@change Result.Failure("Unknown project.")
        store.deleteDirectory(project).getOrElse { return@change Result.Failure(it) }
        store.removeFolderSessionIds(project.cwd).getOrElse { return@change Result.Failure(it) }
        val current = local.value.projects
        val wasSelected = current.selectedFolder == project.folder
        save(current.copy(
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

    private suspend fun assign(project: Project?): Result<SessionLocation, String> {
        if (project == null) return location(null)
        store.directory(project).getOrElse { return Result.Failure(it) }
        if (project.sessionId != null) return location(project)
        val assigned = project.copy(sessionId = UUID.randomUUID().toString())
        val current = local.value.projects
        save(current.copy(projects = current.projects.map { if (it.folder == project.folder) assigned else it }))
            .getOrElse { return Result.Failure(it) }
        return location(assigned)
    }

    private fun location(project: Project?): Result<SessionLocation, String> {
        val id = project?.sessionId ?: store.ensureChatSessionId().getOrElse { return Result.Failure(it) }
        return Result.Success(SessionLocation(id, project?.cwd ?: OPEN_CHAT_CWD,
            if (project == null) ConversationOrigin.OpenChat else ConversationOrigin.Bot))
    }

    private suspend fun save(next: ProjectsState): Result<Unit, String> {
        store.save(next).getOrElse { return Result.Failure(it) }
        local.update { it.copy(projects = next) }
        state.first { it.projects == next }
        return Result.Success(Unit)
    }

    private suspend fun setError(message: String?) {
        local.update { it.copy(error = message) }
        state.first { it.error == (message ?: it.projects.error) }
    }
}
