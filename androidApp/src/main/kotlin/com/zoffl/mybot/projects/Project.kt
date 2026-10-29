package com.zoffl.mybot.projects

import kotlinx.serialization.Serializable

@Serializable
data class Project(
    val id: String,
    val name: String,
    val folder: String,
    val sessionId: String? = null,
)

data class ProjectsState(
    val projects: List<Project> = emptyList(),
    val selectedId: String? = null,
    val error: String? = null,
) {
    val selected: Project? get() = projects.find { it.id == selectedId }
}
