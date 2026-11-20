package com.zoffl.mybot.stateful.projects

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

const val OPEN_CHAT_CWD = "/workspace"

@Serializable
data class Project(
    val name: String,
    val folder: String,
    val sessionId: String? = null,
) {
    @Transient val cwd: String = "/projects/$folder"
}

data class ProjectsState(
    val projects: List<Project> = emptyList(),
    val selectedFolder: String? = null,
    val error: String? = null,
) {
    val selected: Project? = projects.find { it.folder == selectedFolder }
}
