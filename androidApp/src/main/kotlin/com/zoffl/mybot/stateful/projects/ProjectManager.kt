package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ProjectManager(
    private val sessions: ProjectChats,
    private val registry: ProjectSessionRegistry,
    private val repository: StoredProjectRepository,
    private val schedules: ScheduleTasks,
) {
    private val changes = Mutex()
    val state: StateFlow<ProjectsState> = repository.state

    suspend fun createUnselected(name: String, folder: String): Result<Project, String> = changes.withLock { repository.create(name, folder) }

    suspend fun delete(id: String): Result<Unit, String> = changes.withLock {
        val project = repository.project(id).getOrElse { return@withLock Result.Failure(it) }
        repository.checkDirectory(project).getOrElse { return@withLock Result.Failure(it) }
        val cwd = "/projects/${project.folder}"
        val selected = repository.state.value.selectedId == id
        registry.beginDeletion(cwd).getOrElse { return@withLock Result.Failure(it) }
        var removed = false
        try {
            schedules.deleteForDirectory(cwd).getOrElse { return@withLock Result.Failure(it) }
            registry.closeDirectory(cwd).getOrElse { return@withLock Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                repository.remove(project).getOrElse { return@withContext Result.Failure(it) }
                removed = true
                registry.finishDeletion(cwd)
            }.getOrElse { return@withLock Result.Failure(it) }
            if (selected) sessions.restoreSelected().getOrElse { return@withLock Result.Failure(it) }
            Result.Success(Unit)
        } finally {
            withContext(NonCancellable) {
                if (!removed) registry.cancelDeletion(cwd)
            }
        }
    }
}
