package com.zoffl.mybot.stateful.projects

import kotlinx.serialization.Serializable

const val OPEN_CHAT_CWD = "/workspace"

@Serializable
data class Project(
    val name: String,
    val folder: String,
    val sessionId: String? = null,
)

val Project.cwd: String get() = "/projects/$folder"

data class ProjectsState(
    val projects: List<Project> = emptyList(),
    val selectedFolder: String? = null,
    val error: String? = null,
)

val ProjectsState.selected: Project? get() = projects.find { it.folder == selectedFolder }
