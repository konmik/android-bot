package com.zoffl.mybot.stateful.projects

const val OPEN_CHAT_CWD = "/workspace"

data class Project(
    val name: String,
    val folder: String,
)

fun projectCwd(project: Project): String = "/projects/${project.folder}"

data class ProjectsState(
    val projects: List<Project> = emptyList(),
    val selectedFolder: String? = null,
    val error: String? = null,
)

fun selectedProject(state: ProjectsState): Project? = state.projects.find { it.folder == state.selectedFolder }
