package com.zoffl.mybot.projects

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.getOrElse

class ProjectManager constructor(private val sessions: ProjectSessions, private val repository: ProjectRepository, private val deleteScheduledDirectory: DeleteScheduledDirectory) {
    val projects get() = repository.state

    suspend fun create(name: String, folder: String): Result<String, String> = sessions.changeProjects {
        val project = repository.create(name, folder).getOrElse { return@changeProjects Result.Failure(it) }
        sessions.openProject(project.id).getOrElse { return@changeProjects Result.Failure(it) }
        Result.Success(project.id)
    }

    suspend fun createUnselected(name: String, folder: String): Result<Project, String> = sessions.changeProjects { repository.create(name, folder) }

    suspend fun delete(id: String): Result<Unit, String> = sessions.changeProjects {
        val project = repository.project(id).getOrElse { return@changeProjects Result.Failure(it) }
        repository.checkDirectory(project).getOrElse { return@changeProjects Result.Failure(it) }
        val ids = repository.sessionIds(project).getOrElse { return@changeProjects Result.Failure(it) }
        val cwd = "/projects/${project.folder}"
        sessions.removeDirectory(cwd, ids, beforeRemove = { deleteScheduledDirectory(cwd) }, removeRecords = { repository.remove(project) })
    }
}
