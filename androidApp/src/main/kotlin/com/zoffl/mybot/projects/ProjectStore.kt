package com.zoffl.mybot.projects

import android.annotation.SuppressLint
import android.content.Context
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID
import java.nio.file.Files
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import com.zoffl.mybot.runtime.AgentStorage
import java.io.IOException

class ProjectStore(
    context: Context,
    name: String = "projects",
    storage: AgentStorage,
) {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val root = File(context.filesDir, if (name == "linux-projects") "linux/data/projects" else name)

    init {
        if (name == "linux-projects") {
            storage.prepare {}
        }
    }

    fun load(): ProjectsState {
        val items = appJson.decodeFromString<List<Project>>(preferences.getString("items", "[]") ?: "[]")
        return ProjectsState(
            projects = items.map { it.copy(sessionId = it.sessionId?.takeIf { id -> id.isNotBlank() }) },
            selectedId = preferences.getString("selected", null),
        )
    }

    @SuppressLint("UseKtx")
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
        require(!File(root, cleanFolder).exists()) { "This folder already exists." }
        return Project(UUID.randomUUID().toString(), cleanName, cleanFolder).also { directory(it) }
    }

    fun directory(project: Project): File = checkedDirectory(project).apply {
        check(isDirectory || mkdirs()) { "Could not create the project folder." }
    }

    fun checkedDirectory(project: Project): File {
        check(!Files.isSymbolicLink(root.toPath())) { "The projects root must not be a symbolic link." }
        val directory = File(root, project.folder)
        require(directory.canonicalFile.parentFile == root.canonicalFile && !Files.isSymbolicLink(directory.toPath())) {
            "The project folder must be directly inside the projects root."
        }
        return directory
    }

    fun deleteDirectory(project: Project) {
        val directory = checkedDirectory(project)
        if (!directory.exists()) return
        Files.walkFileTree(directory.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }
}
