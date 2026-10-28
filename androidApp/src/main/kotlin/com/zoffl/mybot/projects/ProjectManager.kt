package com.zoffl.mybot.projects

class ProjectManager internal constructor(
    private val sessions: ProjectSessions,
    private val repository: ProjectRepository,
    private val deleteScheduledDirectory: DeleteScheduledDirectory,
) {
    val projects get() = repository.state

    suspend fun create(name: String, folder: String): String = sessions.changeProjects {
        val project = repository.create(name, folder)
        sessions.openProject(project.id)
        project.id
    }

    internal suspend fun createUnselected(name: String, folder: String): Project = sessions.changeProjects {
        repository.create(name, folder)
    }

    suspend fun delete(id: String) = sessions.changeProjects {
        val project = repository.project(id)
        repository.checkDirectory(project)
        val cwd = "/projects/${project.folder}"
        sessions.removeDirectory(cwd, repository.sessionIds(project),
            beforeRemove = { deleteScheduledDirectory(cwd) },
            removeRecords = { repository.remove(project) })
    }
}
