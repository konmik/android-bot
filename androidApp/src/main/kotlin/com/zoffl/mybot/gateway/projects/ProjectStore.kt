package com.zoffl.mybot.gateway.projects

import android.content.Context
import android.util.AtomicFile
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.commitChanges
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.writeAtomically
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ProjectStore(private val context: Context, private val storage: AgentStorage) {
    private val root = storage.projects
    private val folderSessionsFile = AtomicFile(File(storage.sessions, "folders.json"))
    private val identityLock = Any()
    private val folderSessionsLock = Any()
    private var loadedFolderSessions: MutableMap<String, String>? = null

    fun load(): Result<ProjectsState, String> {
        storage.prepare { Result.Success(Unit) }.getOrElse { return Result.Failure(it) }
        return saved()
    }

    fun saved(): Result<ProjectsState, String> = captureResult({ it.message ?: "Could not read projects." }) {
        val preferences = projectPreferences()
        val items = appJson.decodeFromString<List<Project>>(preferences.getString("items", "[]") ?: "[]")
        ProjectsState(
            items.map { it.copy(sessionId = it.sessionId?.takeIf { id -> id.isNotBlank() }) },
            preferences.getString("selected-folder", null),
        )
    }

    fun save(state: ProjectsState): Result<Unit, String> {
        return captureResult({ it.message ?: "Could not save projects." }) {
            projectPreferences().commitChanges("Could not save projects.") {
                putString("items", appJson.encodeToString(state.projects))
                putString("selected-folder", state.selectedFolder)
            }.handleFailure { return Result.Failure(it) }
        }
    }

    fun savedChatSessionId(): Result<String?, String> = synchronized(identityLock) {
        captureResult("Could not read the chat identity.") {
            chatPreferences().getString("session-id", null)?.takeIf { it.isNotBlank() }
        }
    }

    fun ensureChatSessionId(): Result<String, String> = synchronized(identityLock) {
        captureResult({ it.message ?: "Could not read the chat identity." }) {
            val preferences = chatPreferences()
            preferences.getString("session-id", null)?.takeIf { it.isNotBlank() }?.let { return@captureResult it }
            val id = UUID.randomUUID().toString()
            preferences.commitChanges("Could not save the chat identity.") { putString("session-id", id) }
                .handleFailure { return@synchronized Result.Failure(it) }
            id
        }
    }

    fun ensureFolderSessionId(cwd: String): Result<String, String> = synchronized(folderSessionsLock) {
        val ids = folderSessions().getOrElse { return@synchronized Result.Failure(it) }
        ids[cwd]?.let { return@synchronized Result.Success(it) }
        val id = UUID.randomUUID().toString()
        val next = ids + (cwd to id)
        saveFolderSessions(next).getOrElse { return@synchronized Result.Failure(it) }
        ids[cwd] = id
        Result.Success(id)
    }

    fun folderSessionIdsWithin(cwd: String): Result<List<String>, String> = synchronized(folderSessionsLock) {
        val ids = folderSessions().getOrElse { return@synchronized Result.Failure(it) }
        Result.Success(ids.filterKeys { it == cwd || it.startsWith("$cwd/") }.values.toList())
    }

    fun removeFolderSessionIds(cwd: String): Result<Unit, String> = synchronized(folderSessionsLock) {
        val ids = folderSessions().getOrElse { return@synchronized Result.Failure(it) }
        val next = ids.filterKeys { it != cwd && !it.startsWith("$cwd/") }
        saveFolderSessions(next).getOrElse { return@synchronized Result.Failure(it) }
        ids.clear()
        ids.putAll(next)
        Result.Success(Unit)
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
        directory(project).getOrElse { return Result.Failure(it) }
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

    private fun projectPreferences() = context.getSharedPreferences("linux-projects", Context.MODE_PRIVATE)

    private fun chatPreferences() = context.getSharedPreferences("agent-environment", Context.MODE_PRIVATE)

    private fun folderSessions(): Result<MutableMap<String, String>, String> {
        loadedFolderSessions?.let { return Result.Success(it) }
        return captureResult({ it.message ?: "Could not read folder sessions." }) {
            if (folderSessionsFile.baseFile.exists() || File(folderSessionsFile.baseFile.path + ".bak").exists()) {
                folderSessionsFile.openRead().use {
                    appJson.decodeFromString<Map<String, String>>(it.readBytes().toString(Charsets.UTF_8)).toMutableMap()
                }
            } else mutableMapOf()
        }.also { if (it is Result.Success) loadedFolderSessions = it.value }
    }

    private fun saveFolderSessions(ids: Map<String, String>): Result<Unit, String> =
        folderSessionsFile.writeAtomically({ it.message ?: "Could not save folder sessions." }) { output ->
            output.write(appJson.encodeToString(ids).toByteArray(Charsets.UTF_8))
        }
}
