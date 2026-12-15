package com.zoffl.mybot.gateway.projects

import com.zoffl.mybot.util.AppDispatchers
import android.content.Context
import android.util.AtomicFile
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.commitChanges
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.writeAtomically
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class StoredProject(val name: String, val folder: String, val sessionId: String? = null)

data class StoredProjectsSnapshot(val projects: List<StoredProject> = emptyList(), val selectedFolder: String? = null)

class ProjectStore(
    private val context: Context,
    private val storage: AgentStorage,
    private val dispatchers: AppDispatchers,
) {
    private val root = storage.projectsDirectory()
    private val folderSessionsFile = AtomicFile(File(storage.sessionsDirectory(), "folders.json"))
    private val gate = Mutex()
    private var loadedFolderSessions: MutableMap<String, String>? = null

    suspend fun load(): Result<StoredProjectsSnapshot, String> = withContext(dispatchers.io) {
        storage.prepare().getOrElse { return@withContext Result.Failure(it) }
        saved()
    }

    suspend fun saved(): Result<StoredProjectsSnapshot, String> = withContext(dispatchers.io) {
        gate.withLock {
            captureResult({ it.message ?: "Could not read projects." }) {
                val preferences = projectPreferences()
                val items = appJson.decodeFromString<List<StoredProject>>(preferences.getString("items", "[]") ?: "[]")
                StoredProjectsSnapshot(
                    items.map { it.copy(sessionId = it.sessionId?.takeIf { id -> id.isNotBlank() }) },
                    preferences.getString("selected-folder", null),
                )
            }
        }
    }

    suspend fun save(state: StoredProjectsSnapshot): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            captureResult({ it.message ?: "Could not save projects." }) {
                val existingIds = appJson.decodeFromString<List<StoredProject>>(projectPreferences().getString("items", "[]") ?: "[]")
                    .associate { it.folder to it.sessionId?.takeIf { id -> id.isNotBlank() } }
                val serialized = state.projects.map { it.copy(sessionId = it.sessionId ?: existingIds[it.folder]) }
                projectPreferences().commitChanges("Could not save projects.") {
                    putString("items", appJson.encodeToString(serialized))
                    putString("selected-folder", state.selectedFolder)
                }.handleFailure { return@withLock Result.Failure(it) }
            }
        }
    }

    suspend fun savedChatSessionId(): Result<String?, String> = withContext(dispatchers.io) {
        gate.withLock {
            captureResult("Could not read the chat identity.") {
                chatPreferences().getString("session-id", null)?.takeIf { it.isNotBlank() }
            }
        }
    }

    suspend fun ensureOpenChatSessionId(): Result<String, String> = withContext(dispatchers.io) {
        gate.withLock { ensureChatSessionIdLocked() }
    }

    suspend fun ensureFolderSessionId(cwd: String): Result<String, String> = withContext(dispatchers.io) {
        gate.withLock { ensureFolderSessionIdLocked(cwd) }
    }

    suspend fun ensureSessionIdForCwd(cwd: String): Result<String, String> = withContext(dispatchers.io) {
        gate.withLock {
            if (cwd == "/workspace") return@withLock ensureChatSessionIdLocked()
            val folder = cwd.removePrefix("/projects/").takeIf { cwd.startsWith("/projects/") && '/' !in it && it.isNotEmpty() }
            if (folder != null) {
                val preferences = projectPreferences()
                val items = captureResult({ it.message ?: "Could not read projects." }) {
                    appJson.decodeFromString<List<StoredProject>>(preferences.getString("items", "[]") ?: "[]")
                }.getOrElse { return@withLock Result.Failure(it) }
                val index = items.indexOfFirst { it.folder == folder }
                if (index >= 0) {
                    items[index].sessionId?.takeIf { it.isNotBlank() }?.let { return@withLock Result.Success(it) }
                    val id = UUID.randomUUID().toString()
                    val updated = items.toMutableList().apply { this[index] = this[index].copy(sessionId = id) }
                    preferences.commitChanges("Could not save projects.") { putString("items", appJson.encodeToString(updated)) }
                        .handleFailure { return@withLock Result.Failure(it) }
                    return@withLock Result.Success(id)
                }
            }
            ensureFolderSessionIdLocked(cwd)
        }
    }

    suspend fun sessionIdForCwd(cwd: String): Result<String?, String> = withContext(dispatchers.io) {
        gate.withLock {
            if (cwd == "/workspace") {
                return@withLock captureResult("Could not read the chat identity.") {
                    chatPreferences().getString("session-id", null)?.takeIf { it.isNotBlank() }
                }
            }
            val folder = cwd.removePrefix("/projects/").takeIf { cwd.startsWith("/projects/") && '/' !in it && it.isNotEmpty() }
            if (folder != null) {
                val items = captureResult({ it.message ?: "Could not read projects." }) {
                    appJson.decodeFromString<List<StoredProject>>(projectPreferences().getString("items", "[]") ?: "[]")
                }.getOrElse { return@withLock Result.Failure(it) }
                items.firstOrNull { it.folder == folder }?.sessionId?.takeIf { it.isNotBlank() }?.let { return@withLock Result.Success(it) }
            }
            val ids = folderSessions().getOrElse { return@withLock Result.Failure(it) }
            Result.Success(ids[cwd])
        }
    }

    suspend fun checkFolderSessionsWithin(cwd: String): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { folderSessions().let { if (it is Result.Failure) it else Result.Success(Unit) } }
    }

    suspend fun removeFolderSessionIds(cwd: String): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            val ids = folderSessions().getOrElse { return@withLock Result.Failure(it) }
            val next = ids.filterKeys { it != cwd && !it.startsWith("$cwd/") }
            saveFolderSessions(next).getOrElse { return@withLock Result.Failure(it) }
            ids.clear()
            ids.putAll(next)
            Result.Success(Unit)
        }
    }

    suspend fun create(name: String, folder: String, existingFolders: Set<String>): Result<StoredProject, String> = withContext(dispatchers.io) {
        gate.withLock {
            val cleanName = name.trim()
            val cleanFolder = folder.trim()
            if (cleanName.isEmpty()) return@withLock Result.Failure("Enter a project name.")
            if (cleanFolder.isEmpty() || cleanFolder == "." || cleanFolder == ".." || cleanFolder.any { it == '/' || it == '\\' || it.isISOControl() }) {
                return@withLock Result.Failure("Enter a single folder name.")
            }
            if (cleanFolder in existingFolders) return@withLock Result.Failure("This folder already belongs to a project.")
            createDirectoryLocked(cleanFolder).getOrElse { return@withLock Result.Failure(it) }
            Result.Success(StoredProject(cleanName, cleanFolder))
        }
    }

    suspend fun ensureProjectDirectory(folder: String): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { ensureDirectoryLocked(folder).let { if (it is Result.Failure) it else Result.Success(Unit) } }
    }

    suspend fun checkProjectDirectory(folder: String): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { checkedDirectoryLocked(folder).let { if (it is Result.Failure) it else Result.Success(Unit) } }
    }

    suspend fun readInstructions(folder: String): Result<String?, String> = withContext(dispatchers.io) {
        val directory = checkedDirectoryLocked(folder).getOrElse { return@withContext Result.Failure(it) }
        val path = directory.toPath().resolve("AGENTS.md")
        val error = "Could not read AGENTS.md."
        captureResult(error) {
            try {
                if (!Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
                    return@withContext Result.Failure(error)
                }
                Files.newInputStream(path, NOFOLLOW_LINKS).bufferedReader().use { it.readText() }
            } catch (_: NoSuchFileException) { null }
        }
    }

    suspend fun deleteDirectory(folder: String): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock {
            val directory = checkedDirectoryLocked(folder).getOrElse { return@withLock Result.Failure(it) }
            if (!directory.exists()) return@withLock Result.Success(Unit)
            captureResult({ it.message ?: "Could not delete the project folder." }) {
                Files.walkFileTree(directory.toPath(), object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.delete(file); return FileVisitResult.CONTINUE
                    }
                    override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                        if (error != null) throw error
                        Files.delete(dir); return FileVisitResult.CONTINUE
                    }
                })
                Unit
            }
        }
    }

    private fun ensureChatSessionIdLocked(): Result<String, String> = captureResult({ it.message ?: "Could not read the chat identity." }) {
        val preferences = chatPreferences()
        preferences.getString("session-id", null)?.takeIf { it.isNotBlank() }?.let { return@captureResult it }
        val id = UUID.randomUUID().toString()
        preferences.commitChanges("Could not save the chat identity.") { putString("session-id", id) }
            .handleFailure { return Result.Failure(it) }
        id
    }

    private fun ensureFolderSessionIdLocked(cwd: String): Result<String, String> {
        val ids = folderSessions().getOrElse { return Result.Failure(it) }
        ids[cwd]?.let { return Result.Success(it) }
        val id = UUID.randomUUID().toString()
        val next = ids + (cwd to id)
        saveFolderSessions(next).getOrElse { return Result.Failure(it) }
        ids[cwd] = id
        return Result.Success(id)
    }

    private fun createDirectoryLocked(folder: String): Result<File, String> {
        val directory = checkedDirectoryLocked(folder).getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Could not create the project folder." }) {
            Files.createDirectories(root.toPath())
            try {
                Files.createDirectory(directory.toPath())
            } catch (_: FileAlreadyExistsException) {
                return Result.Failure("This folder already exists.")
            }
            directory
        }
    }

    private fun ensureDirectoryLocked(folder: String): Result<File, String> {
        val directory = checkedDirectoryLocked(folder).getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: "Could not create the project folder." }) {
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not create the project folder.")
            directory
        }
    }

    private fun checkedDirectoryLocked(folder: String): Result<File, String> = captureResult({ it.message ?: "Could not read the project folder." }) {
        if (Files.isSymbolicLink(root.toPath())) return Result.Failure("The projects root must not be a symbolic link.")
        val directory = File(root, folder)
        if (directory.canonicalFile.parentFile != root.canonicalFile || Files.isSymbolicLink(directory.toPath())) {
            return Result.Failure("The project folder must be directly inside the projects root.")
        }
        directory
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
