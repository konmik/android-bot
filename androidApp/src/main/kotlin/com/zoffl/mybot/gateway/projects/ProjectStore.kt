package com.zoffl.mybot.gateway.projects


import android.content.Context
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.commitChanges
import com.zoffl.mybot.gateway.runtime.AgentStorage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ProjectStore(context: Context, private val storage: AgentStorage) {
    private val preferences by lazy { context.getSharedPreferences("linux-projects", Context.MODE_PRIVATE) }
    private val root = storage.projects

    fun load(): Result<ProjectsState, String> {
        storage.prepare { Result.Success(Unit) }.getOrElse { return Result.Failure(it) }
        return saved()
    }

    fun saved(): Result<ProjectsState, String> {
        return captureResult({ it.message ?: "Could not read projects." }) {
            val items = appJson.decodeFromString<List<Project>>(preferences.getString("items", "[]") ?: "[]")
            ProjectsState(items.map { it.copy(sessionId = it.sessionId?.takeIf { id -> id.isNotBlank() }) }, preferences.getString("selected-folder", null))
        }
    }

    fun save(state: ProjectsState): Result<Unit, String> {
        return captureResult({ it.message ?: "Could not save projects." }) {
            preferences.commitChanges("Could not save projects.") {
                putString("items", appJson.encodeToString(state.projects))
                putString("selected-folder", state.selectedFolder)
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
        val project = Project(cleanName, cleanFolder)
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

    suspend fun readInstructions(project: Project): Result<String?, String> = withContext(Dispatchers.IO) {
        val directory = checkedDirectory(project).getOrElse { return@withContext Result.Failure(it) }
        val path = directory.toPath().resolve("AGENTS.md")
        val error = "Could not read AGENTS.md."
        captureResult(error) {
            try {
                if (!Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
                    return@withContext Result.Failure(error)
                }
                Files.newInputStream(path, NOFOLLOW_LINKS).bufferedReader().use { it.readText() }
            } catch (_: NoSuchFileException) {
                null
            }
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
