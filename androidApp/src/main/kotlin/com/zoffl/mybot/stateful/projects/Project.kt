package com.zoffl.mybot.stateful.projects

import kotlinx.serialization.Serializable
import com.zoffl.mybot.result.Result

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
    val chatSessionId: Result<String, String> = Result.Failure("The chat session is unavailable."),
) {
    val selected: Project? get() = projects.find { it.id == selectedId }
}
