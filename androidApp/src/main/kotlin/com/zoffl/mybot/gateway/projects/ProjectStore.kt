package com.zoffl.mybot.gateway.projects

import android.content.Context
import com.zoffl.mybot.result.map
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.storage.commitChanges
import com.zoffl.mybot.gateway.runtime.AgentStorage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState

class ProjectStore(context: Context, private val name: String = "projects", private val storage: AgentStorage) {
    private val preferences by lazy { context.getSharedPreferences(name, Context.MODE_PRIVATE) }
    private val root = File(context.filesDir, if (name == "linux-projects") "linux/data/projects" else name)

    fun load(): Result<ProjectsState, String> {
        if (name == "linux-projects") storage.prepare { Result.Success(Unit) }.getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Could not read projects." }) {
            val items = appJson.decodeFromString<List<Project>>(preferences.getString("items", "[]") ?: "[]")
            ProjectsState(items.map { it.copy(sessionId = it.sessionId?.takeIf { id -> id.isNotBlank() }) }, preferences.getString("selected", null))
        }
    }

    fun save(state: ProjectsState): Result<Unit, String> {
        return captureResult({ it.message ?: "Could not save projects." }) {
            preferences.commitChanges("Could not save projects.") {
                putString("items", appJson.encodeToString(state.projects))
                putString("selected", state.selectedId)
            }.handleFailure { return Result.Failure(it) }
        }
    }

    fun create(name: String, folder: String, state: ProjectsState): Result<Project, String> {
        val cleanName = name.trim()
        val cleanFolder = folder.trim()
        if (cleanName.isEmpty()) return Result.Failure("Enter a project name.")
        if (cleanFolder.isEmpty() || cleanFolder == "." || cleanFolder == ".." || cleanFolder.any { it == '/' || it == '\\' || it.isISOControl() }) {
            return Result.Failure("Enter a single folder name.")
        }
        if (state.projects.any { it.folder == cleanFolder }) return Result.Failure("This folder already belongs to a project.")
        if (File(root, cleanFolder).exists()) return Result.Failure("This folder already exists.")
        val project = Project(UUID.randomUUID().toString(), cleanName, cleanFolder)
        directory(project).map {}.getOrElse { return Result.Failure(it) }
        return Result.Success(project)
    }

    fun directory(project: Project): Result<File, String> {
        val directory = checkedDirectory(project).getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Could not create the project folder." }) {
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not create the project folder.")
            directory
        }
    }

    fun checkedDirectory(project: Project): Result<File, String> {
        return captureResult({ it.message ?: "Could not read the project folder." }) {
        if (Files.isSymbolicLink(root.toPath())) return Result.Failure("The projects root must not be a symbolic link.")
        val directory = File(root, project.folder)
        if (directory.canonicalFile.parentFile != root.canonicalFile || Files.isSymbolicLink(directory.toPath())) {
            return Result.Failure("The project folder must be directly inside the projects root.")
        }
        directory
    }
    }

    fun deleteDirectory(project: Project): Result<Unit, String> {
        val directory = checkedDirectory(project).getOrElse { return Result.Failure(it) }
        if (!directory.exists()) return Result.Success(Unit)
        return captureResult({ it.message ?: "Could not delete the project folder." }) {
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
}
