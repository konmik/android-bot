package com.zoffl.mybot.projects

import android.content.Context
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID
import kotlinx.serialization.encodeToString

internal class ProjectStore(context: Context, name: String = "projects") {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val root = File(context.filesDir, name)

    fun load(): ProjectsState {
        val items = appJson.decodeFromString<List<Project>>(preferences.getString("items", "[]") ?: "[]")
        return ProjectsState(
            projects = items.map { it.copy(sessionId = it.sessionId?.takeIf { id -> id.isNotBlank() }) },
            selectedId = preferences.getString("selected", null),
        )
    }

    fun save(state: ProjectsState) {
        check(preferences.edit().putString("items", appJson.encodeToString(state.projects))
            .putString("selected", state.selectedId).commit()) { "Could not save projects." }
    }

    fun create(name: String, folder: String, state: ProjectsState): Project {
        val cleanName = name.trim()
        val cleanFolder = folder.trim()
        require(cleanName.isNotEmpty()) { "Enter a project name." }
        require(cleanFolder.isNotEmpty() && cleanFolder != "." && cleanFolder != ".." &&
            cleanFolder.none { it == '/' || it == '\\' || it.isISOControl() }) { "Enter a single folder name." }
        require(state.projects.none { it.folder == cleanFolder }) { "This folder already belongs to a project." }
        return Project(UUID.randomUUID().toString(), cleanName, cleanFolder).also { directory(it) }
    }

    fun directory(project: Project): File = File(root, project.folder).apply {
        check(isDirectory || mkdirs()) { "Could not create the project folder." }
    }
}
