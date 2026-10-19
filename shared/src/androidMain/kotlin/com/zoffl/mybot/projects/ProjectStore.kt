package com.zoffl.mybot.projects

import android.content.Context
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal class ProjectStore(context: Context) {
    private val preferences = context.getSharedPreferences("projects", Context.MODE_PRIVATE)
    private val root = File(context.filesDir, "projects")

    fun load(): ProjectsState {
        val items = JSONArray(preferences.getString("items", "[]"))
        return ProjectsState(
            projects = (0 until items.length()).map { index ->
                val item = items.getJSONObject(index)
                Project(item.getString("id"), item.getString("name"), item.getString("folder"),
                    item.optString("sessionId").takeIf { it.isNotBlank() })
            },
            selectedId = preferences.getString("selected", null),
        )
    }

    fun save(state: ProjectsState) {
        val items = JSONArray()
        state.projects.forEach { project ->
            items.put(JSONObject().put("id", project.id).put("name", project.name)
                .put("folder", project.folder).put("sessionId", project.sessionId))
        }
        check(preferences.edit().putString("items", items.toString())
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
