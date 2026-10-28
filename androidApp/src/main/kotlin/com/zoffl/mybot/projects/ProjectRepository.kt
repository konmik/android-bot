package com.zoffl.mybot.projects

import com.zoffl.mybot.runtime.AgentStorage
import com.zoffl.mybot.runtime.ChatIdentityStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SessionLocation(val id: String, val directory: File?, val cwd: String)

internal class ProjectRepository(
    private val store: ProjectStore,
    private val identityStore: ChatIdentityStore,
    storage: AgentStorage,
) {
    private var identity = runCatching { identityStore.current() }
    private val folders = FolderSessionIds(storage.sessions)
    private val mutableState = MutableStateFlow(store.load())
    val state = mutableState.asStateFlow()
    val chatSessionId get() = identity.getOrThrow()

    fun create(name: String, folder: String): Project {
        val current = state.value
        val project = store.create(name, folder, current)
        save(current.copy(projects = current.projects + project))
        return project
    }

    fun project(id: String): Project = state.value.projects.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Unknown project.")

    fun checkDirectory(project: Project) { store.checkedDirectory(project) }

    fun sessionIds(project: Project): Set<String> =
        (listOfNotNull(project.sessionId) + folders.within("/projects/${project.folder}")).toSet()

    fun remove(project: Project) {
        store.deleteDirectory(project)
        folders.removeDirectory("/projects/${project.folder}")
        val current = state.value
        save(current.copy(projects = current.projects.filter { it.id != project.id },
            selectedId = current.selectedId.takeUnless { it == project.id }))
    }

    fun clearSession() {
        val current = state.value
        if (current.selectedId == null) identity = Result.success(identityStore.replace())
        save(current.copy(projects = current.projects.map { if (it.id == current.selectedId) it.copy(sessionId = null) else it }))
    }

    fun select(id: String?): SessionLocation {
        identity.getOrThrow()
        val current = state.value
        val project = id?.let(::project)?.let { it.copy(sessionId = it.sessionId ?: UUID.randomUUID().toString()) }
        val location = location(project)
        save(current.copy(selectedId = id, projects = current.projects.map { if (it.id == id) checkNotNull(project) else it }))
        return location
    }

    fun forDirectory(cwd: String): SessionLocation {
        if (cwd == "/workspace") return SessionLocation(chatSessionId, null, cwd)
        val current = state.value
        val project = current.projects.firstOrNull { cwd == "/projects/${it.folder}" }
            ?: return SessionLocation(folders.forDirectory(cwd), null, cwd)
        val assigned = project.copy(sessionId = project.sessionId ?: UUID.randomUUID().toString())
        save(current.copy(projects = current.projects.map { if (it.id == project.id) assigned else it }))
        return location(assigned)
    }

    private fun location(project: Project?): SessionLocation = SessionLocation(
        project?.sessionId ?: chatSessionId,
        project?.let(store::directory),
        project?.let { "/projects/${it.folder}" } ?: "/workspace",
    )

    private fun save(next: ProjectsState) {
        store.save(next)
        mutableState.value = next
    }
}
