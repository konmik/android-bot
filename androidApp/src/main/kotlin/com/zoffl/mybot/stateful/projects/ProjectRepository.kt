package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import com.zoffl.mybot.gateway.projects.FolderSessionIds
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.chat.ConversationOrigin

data class SessionLocation(val id: String, val directory: File?, val cwd: String, val origin: ConversationOrigin)

class StoredProjectRepository(private val store: ProjectStore, private val identityStore: ChatIdentityStore, storage: AgentStorage) {
    private val initialIdentity = identityStore.current()
    private val folders = FolderSessionIds(storage.sessions)
    private val loaded = store.load()
    private val mutableState = MutableStateFlow<ProjectsState>(when (loaded) {
        is Result.Success -> loaded.value
        is Result.Failure -> ProjectsState(error = loaded.error)
    }.copy(chatSessionId = initialIdentity))
    val state = mutableState.asStateFlow()

    fun create(name: String, folder: String): Result<Project, String> {
        initialized().getOrElse { return Result.Failure(it) }
        val current = state.value
        val project = store.create(name, folder, current).getOrElse { return Result.Failure(it) }
        save(current.copy(projects = current.projects + project)).getOrElse { return Result.Failure(it) }
        return Result.Success(project)
    }

    fun project(id: String): Result<Project, String> {
        initialized().getOrElse { return Result.Failure(it) }
        return state.value.projects.firstOrNull { it.id == id }?.let { Result.Success(it) } ?: Result.Failure("Unknown project.")
    }

    fun checkDirectory(project: Project): Result<Unit, String> {
        return store.checkedDirectory(project).map { }
    }

    fun sessionIds(project: Project): Result<Set<String>, String> {
        val nested = folders.within("/projects/${project.folder}").getOrElse { return Result.Failure(it) }
        return Result.Success((listOfNotNull(project.sessionId) + nested).toSet())
    }

    fun remove(project: Project): Result<Unit, String> {
        initialized().getOrElse { return Result.Failure(it) }
        store.deleteDirectory(project).getOrElse { return Result.Failure(it) }
        folders.removeDirectory("/projects/${project.folder}").getOrElse { return Result.Failure(it) }
        val current = state.value
        return save(current.copy(projects = current.projects.filter { it.id != project.id }, selectedId = current.selectedId.takeUnless { it == project.id }))
    }

    fun select(id: String?): Result<SessionLocation, String> {
        initialized().getOrElse { return Result.Failure(it) }
        val current = state.value
        val project = if (id == null) null else project(id).getOrElse { return Result.Failure(it) }.let { it.copy(sessionId = it.sessionId ?: UUID.randomUUID().toString()) }
        val location = location(project).getOrElse { return Result.Failure(it) }
        save(current.copy(selectedId = id, projects = current.projects.map { if (it.id == id && project != null) project else it })).getOrElse { return Result.Failure(it) }
        return Result.Success(location)
    }

    fun forDirectory(cwd: String): Result<SessionLocation, String> {
        initialized().getOrElse { return Result.Failure(it) }
        if (cwd == "/workspace") return Result.Success(SessionLocation(state.value.chatSessionId.getOrElse { return Result.Failure(it) }, null, cwd, ConversationOrigin.OpenChat))
        val current = state.value
        val project = current.projects.firstOrNull { cwd == "/projects/${it.folder}" }
        if (project == null) return Result.Success(SessionLocation(folders.forDirectory(cwd).getOrElse { return Result.Failure(it) }, null, cwd, ConversationOrigin.Bot))
        val assigned = project.copy(sessionId = project.sessionId ?: UUID.randomUUID().toString())
        save(current.copy(projects = current.projects.map { if (it.id == project.id) assigned else it })).getOrElse { return Result.Failure(it) }
        return location(assigned)
    }

    fun forScheduledDirectory(cwd: String): Result<SessionLocation, String> {
        val location = forDirectory(cwd).getOrElse { return Result.Failure(it) }
        val id = folders.createScheduled(cwd).getOrElse { return Result.Failure(it) }
        return Result.Success(location.copy(id = id, origin = ConversationOrigin.Scheduled))
    }

    private fun initialized(): Result<Unit, String> {
        if (loaded is Result.Failure) return loaded
        val currentIdentity = state.value.chatSessionId
        if (currentIdentity is Result.Failure) return currentIdentity
        return Result.Success(Unit)
    }

    private fun location(project: Project?): Result<SessionLocation, String> {
        val id = project?.sessionId ?: state.value.chatSessionId.getOrElse { return Result.Failure(it) }
        val directory = if (project == null) null else store.directory(project).getOrElse { return Result.Failure(it) }
        return Result.Success(SessionLocation(id, directory, project?.let { "/projects/${it.folder}" } ?: "/workspace", if (project == null) ConversationOrigin.OpenChat else ConversationOrigin.Bot))
    }

    private fun save(next: ProjectsState): Result<Unit, String> {
        store.save(next).getOrElse { return Result.Failure(it) }
        mutableState.value = next
        return Result.Success(Unit)
    }
}
