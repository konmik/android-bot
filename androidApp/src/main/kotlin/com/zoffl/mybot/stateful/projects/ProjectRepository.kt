package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.gateway.projects.FolderSessionIds
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SessionLocation(val id: String, val cwd: String, val origin: ConversationOrigin)

class StoredProjectRepository(
    private val store: ProjectStore,
    identityStore: ChatIdentityStore,
    storage: AgentStorage,
    private val dispatcher: CoroutineDispatcher,
) {
    private val folders = FolderSessionIds(storage.sessions)
    private val gate = Mutex()
    private val loaded = store.load()
    private val mutableState = MutableStateFlow<ProjectsState>(when (val result = loaded) {
        is Result.Success -> result.value
        is Result.Failure -> ProjectsState(error = result.error)
    }.copy(chatSessionId = identityStore.current()))
    val state = mutableState.asStateFlow()

    private fun initialized(): Result<Unit, String> {
        if (loaded is Result.Failure) return loaded
        state.value.chatSessionId.getOrElse { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    suspend fun create(name: String, folder: String): Result<Project, String> = withContext(dispatcher) {
        gate.withLock {
            initialized().getOrElse { return@withLock Result.Failure(it) }
            val current = state.value
            val project = store.create(name, folder, current).getOrElse { return@withLock Result.Failure(it) }
            when (val saved = save(current.copy(projects = current.projects + project))) {
                is Result.Success -> Result.Success(project)
                is Result.Failure -> {
                    val removed = store.deleteDirectory(project)
                    Result.Failure(saved.error + if (removed is Result.Failure) " ${removed.error}" else "")
                }
            }
        }
    }

    fun project(id: String): Result<Project, String> {
        initialized().getOrElse { return Result.Failure(it) }
        return state.value.projects.firstOrNull { it.id == id }?.let { Result.Success(it) } ?: Result.Failure("Unknown project.")
    }

    suspend fun checkDirectory(project: Project): Result<Unit, String> = withContext(dispatcher) {
        store.checkedDirectory(project).getOrElse { return@withContext Result.Failure(it) }
        folders.within("/projects/${project.folder}").map { }
    }

    suspend fun remove(project: Project): Result<Unit, String> = withContext(dispatcher) {
        gate.withLock {
            initialized().getOrElse { return@withLock Result.Failure(it) }
            if (state.value.projects.none { it.id == project.id }) return@withLock Result.Failure("Unknown project.")
            store.deleteDirectory(project).getOrElse { return@withLock Result.Failure(it) }
            folders.removeDirectory("/projects/${project.folder}").getOrElse { return@withLock Result.Failure(it) }
            val current = state.value
            save(current.copy(projects = current.projects.filter { it.id != project.id }, selectedId = current.selectedId.takeUnless { it == project.id }))
        }
    }

    suspend fun select(id: String?): Result<SessionLocation, String> = withContext(dispatcher) {
        gate.withLock {
            initialized().getOrElse { return@withLock Result.Failure(it) }
            val current = state.value
            val assigned = id?.let { project(it).getOrElse { message -> return@withLock Result.Failure(message) } }
                ?.let { it.copy(sessionId = it.sessionId ?: UUID.randomUUID().toString()) }
            if (assigned != null) store.directory(assigned).getOrElse { return@withLock Result.Failure(it) }
            save(current.copy(selectedId = id, projects = current.projects.map { if (it.id == id && assigned != null) assigned else it }))
                .getOrElse { return@withLock Result.Failure(it) }
            location(assigned)
        }
    }

    suspend fun selectedLocation(): Result<SessionLocation, String> = withContext(dispatcher) {
        gate.withLock {
            initialized().getOrElse { return@withLock Result.Failure(it) }
            val selected = state.value.selectedId?.let { project(it).getOrElse { message -> return@withLock Result.Failure(message) } }
            assign(selected)
        }
    }

    suspend fun forDirectory(cwd: String): Result<SessionLocation, String> = withContext(dispatcher) {
        gate.withLock {
            initialized().getOrElse { return@withLock Result.Failure(it) }
            if (!cwd.startsWith('/') || '\\' in cwd || cwd.split('/').any { it == "." || it == ".." }) return@withLock Result.Failure("Invalid conversation folder.")
            val directory = "/" + cwd.split('/').filter { it.isNotEmpty() }.joinToString("/")
            if (directory == "/workspace") return@withLock location(null)
            val project = state.value.projects.firstOrNull { directory == "/projects/${it.folder}" }
            if (project != null) return@withLock assign(project)
            Result.Success(SessionLocation(folders.forDirectory(directory).getOrElse { return@withLock Result.Failure(it) }, directory, ConversationOrigin.Bot))
        }
    }

    private fun assign(project: Project?): Result<SessionLocation, String> {
        if (project == null) return location(null)
        store.directory(project).getOrElse { return Result.Failure(it) }
        if (project.sessionId != null) return location(project)
        val assigned = project.copy(sessionId = UUID.randomUUID().toString())
        save(state.value.copy(projects = state.value.projects.map { if (it.id == project.id) assigned else it })).getOrElse { return Result.Failure(it) }
        return location(assigned)
    }

    private fun location(project: Project?): Result<SessionLocation, String> {
        val id = project?.sessionId ?: state.value.chatSessionId.getOrElse { return Result.Failure(it) }
        return Result.Success(SessionLocation(id, project?.let { "/projects/${it.folder}" } ?: "/workspace",
            if (project == null) ConversationOrigin.OpenChat else ConversationOrigin.Bot))
    }

    private fun save(next: ProjectsState): Result<Unit, String> {
        store.save(next).getOrElse { return Result.Failure(it) }
        mutableState.value = next
        return Result.Success(Unit)
    }
}
