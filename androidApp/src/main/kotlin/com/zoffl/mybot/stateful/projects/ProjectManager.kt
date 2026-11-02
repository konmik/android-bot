package com.zoffl.mybot.stateful.projects

import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse

class ProjectManager(private val sessions: ProjectChats, private val repository: StoredProjectRepository, private val deleteScheduledDirectory: ScheduleTasks) {
    val projects get() = repository.state

    suspend fun createUnselected(name: String, folder: String): Result<Project, String> = sessions.changeProjects { repository.create(name, folder) }

    suspend fun delete(id: String): Result<Unit, String> = sessions.changeProjects {
        val project = repository.project(id).getOrElse { return@changeProjects Result.Failure(it) }
        repository.checkDirectory(project).getOrElse { return@changeProjects Result.Failure(it) }
        val ids = repository.sessionIds(project).getOrElse { return@changeProjects Result.Failure(it) }
        val cwd = "/projects/${project.folder}"
        sessions.removeDirectory(cwd, ids, beforeRemove = { deleteScheduledDirectory.deleteForDirectory(cwd) }, removeRecords = { repository.remove(project) })
    }
}
