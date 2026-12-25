package com.zoffl.android.bot.gateway.projects

import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.commitChanges
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.writeAtomically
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
    storage: AgentStorage,
    private val dispatchers: AppDispatchers,
) {
    private val root = storage.projectsDirectory()
    private val folderSessionsFile = AtomicFile(File(storage.sessionsDirectory(), "folders.json"))
    private val gate = Mutex()
    private var loadedFolderSessions: MutableMap<String, String>? = null

    suspend fun load(): Result<StoredProjectsSnapshot, String> = saved()

    suspend fun saved(): Result<StoredProjectsSnapshot, String> = withContext(dispatchers.io) {
        gate.withLock { readSavedLocked() }
    }

    suspend fun save(state: StoredProjectsSnapshot): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { saveLocked(state) }
    }

    suspend fun savedChatSessionId(): Result<String?, String> = withContext(dispatchers.io) {
        gate.withLock { readChatSessionIdLocked() }
    }

    suspend fun ensureOpenChatSessionId(): Result<String, String> = withContext(dispatchers.io) {
        gate.withLock { ensureChatSessionIdLocked() }
    }

    suspend fun ensureFolderSessionId(cwd: String): Result<String, String> = withContext(dispatchers.io) {
        gate.withLock { ensureFolderSessionIdLocked(cwd) }
    }

    suspend fun ensureSessionIdForCwd(cwd: String): Result<String, String> = withContext(dispatchers.io) {
        gate.withLock { ensureSessionIdForCwdLocked(cwd) }
    }

    suspend fun sessionIdForCwd(cwd: String): Result<String?, String> = withContext(dispatchers.io) {
        gate.withLock { sessionIdForCwdLocked(cwd) }
    }

    suspend fun sessionIdsForCwd(cwd: String): Result<List<String>, String> = withContext(dispatchers.io) {
        gate.withLock { sessionIdsForCwdLocked(cwd) }
    }

    suspend fun checkFolderSessionsWithin(cwd: String): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { folderSessions().let { if (it is Result.Failure) it else Result.Success(Unit) } }
    }

    suspend fun removeFolderSessionIds(cwd: String): Result<Unit, String> = withContext(dispatchers.io) {
        gate.withLock { removeFolderSessionIdsLocked(cwd) }
    }

    suspend fun create(name: String, folder: String, existingFolders: Set<String>): Result<StoredProject, String> = withContext(dispatchers.io) {
        gate.withLock { createLocked(name, folder, existingFolders) }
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
        val error = context.getString(R.string.projects_error_read_agents)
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
            captureResult({ it.message ?: context.getString(R.string.projects_error_delete_folder) }) {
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

    private fun readSavedLocked(): Result<StoredProjectsSnapshot, String> =
        captureResult(::readProjectsError) { decodeSavedSnapshot() }

    private fun decodeSavedSnapshot(): StoredProjectsSnapshot {
        val preferences = projectPreferences()
        val items = decodeStoredProjects(preferences).map(::normalizeProjectSessionId)
        return StoredProjectsSnapshot(items, preferences.getString("selected-folder", null))
    }

    private fun saveLocked(state: StoredProjectsSnapshot): Result<Unit, String> =
        captureResult(::saveProjectsError) { writeSavedProjectsLocked(state) }.getOrElse { Result.Failure(it) }

    private fun writeSavedProjectsLocked(state: StoredProjectsSnapshot): Result<Unit, String> {
        val preferences = projectPreferences()
        val existingIds = existingSessionIds(decodeStoredProjects(preferences))
        val serialized = state.projects.map { preserveSessionId(it, existingIds) }
        return preferences.commitChanges(context.getString(R.string.projects_error_save)) {
            putString("items", appJson.encodeToString(serialized))
            putString("selected-folder", state.selectedFolder)
        }
    }

    private fun existingSessionIds(items: List<StoredProject>): Map<String, String?> {
        val map = mutableMapOf<String, String?>()
        for (item in items) map[item.folder] = blankToNull(item.sessionId)
        return map
    }

    private fun preserveSessionId(item: StoredProject, existingIds: Map<String, String?>): StoredProject =
        item.copy(sessionId = item.sessionId ?: existingIds[item.folder])

    private fun readChatSessionIdLocked(): Result<String?, String> =
        captureResult(context.getString(R.string.projects_error_read_chat_identity)) {
            blankToNull(chatPreferences().getString("session-id", null))
        }

    private fun ensureSessionIdForCwdLocked(cwd: String): Result<String, String> {
        if (cwd == "/workspace") return ensureChatSessionIdLocked()
        val folder = extractProjectFolder(cwd)
        if (folder != null) {
            val found = ensureProjectSessionIdLocked(folder)
            if (found != null) return found
        }
        return ensureFolderSessionIdLocked(cwd)
    }

    private fun ensureProjectSessionIdLocked(folder: String): Result<String, String>? {
        val preferences = captureResult(::readProjectsError) { projectPreferences() }.getOrElse { return Result.Failure(it) }
        val itemsResult = readStoredProjects(preferences)
        if (itemsResult is Result.Failure) return itemsResult
        val items = (itemsResult as Result.Success).value
        val index = findProjectIndex(items, folder)
        if (index < 0) return null
        return assignProjectSessionId(preferences, items, index)
    }

    private fun assignProjectSessionId(
        preferences: SharedPreferences,
        items: List<StoredProject>,
        index: Int,
    ): Result<String, String> {
        blankToNull(items[index].sessionId)?.let { return Result.Success(it) }
        val id = UUID.randomUUID().toString()
        val updated = items.toMutableList()
        updated[index] = updated[index].copy(sessionId = id)
        val saved = preferences.commitChanges(context.getString(R.string.projects_error_save)) {
            putString("items", appJson.encodeToString(updated))
        }
        return if (saved is Result.Failure) saved else Result.Success(id)
    }

    private fun sessionIdForCwdLocked(cwd: String): Result<String?, String> {
        if (cwd == "/workspace") return readChatSessionIdLocked()
        val folder = extractProjectFolder(cwd)
        if (folder != null) {
            val found = findProjectSessionIdLocked(folder)
            if (found != null) return found
        }
        return lookupFolderSessionIdLocked(cwd)
    }

    private fun sessionIdsForCwdLocked(cwd: String): Result<List<String>, String> {
        val primary = sessionIdForCwdLocked(cwd).getOrElse { return Result.Failure(it) }
        val folderIds = folderSessions().getOrElse { return Result.Failure(it) }
        val ids = LinkedHashSet<String>()
        if (primary != null) ids.add(primary)
        val prefix = "$cwd/"
        for ((path, id) in folderIds) {
            if (path == cwd || path.startsWith(prefix)) ids.add(id)
        }
        return Result.Success(ids.toList())
    }

    private fun findProjectSessionIdLocked(folder: String): Result<String?, String>? {
        val itemsResult = captureResult(::readProjectsError) { decodeStoredProjects(projectPreferences()) }
        if (itemsResult is Result.Failure) return itemsResult
        return findSessionIdInProjects((itemsResult as Result.Success).value, folder)
    }

    private fun findSessionIdInProjects(items: List<StoredProject>, folder: String): Result<String?, String>? {
        val index = findProjectIndex(items, folder)
        if (index < 0) return null
        return wrapOptionalSessionId(blankToNull(items[index].sessionId))
    }

    private fun wrapOptionalSessionId(sessionId: String?): Result<String?, String>? =
        if (sessionId != null) Result.Success(sessionId) else null

    private fun lookupFolderSessionIdLocked(cwd: String): Result<String?, String> {
        val ids = folderSessions()
        if (ids is Result.Failure) return ids
        return Result.Success((ids as Result.Success).value[cwd])
    }

    private fun removeFolderSessionIdsLocked(cwd: String): Result<Unit, String> {
        val ids = folderSessions().getOrElse { return Result.Failure(it) }
        val next = ids.filterKeys { it != cwd && !it.startsWith("$cwd/") }
        saveFolderSessions(next).getOrElse { return Result.Failure(it) }
        ids.clear()
        ids.putAll(next)
        return Result.Success(Unit)
    }

    private fun createLocked(name: String, folder: String, existingFolders: Set<String>): Result<StoredProject, String> {
        val cleanName = name.trim()
        val cleanFolder = folder.trim()
        validateProjectCreation(cleanName, cleanFolder, existingFolders)?.let { return Result.Failure(it) }
        val created = createDirectoryLocked(cleanFolder)
        if (created is Result.Failure) return created
        return Result.Success(StoredProject(cleanName, cleanFolder))
    }

    private fun validateProjectCreation(cleanName: String, cleanFolder: String, existingFolders: Set<String>): String? {
        if (cleanName.isEmpty()) return context.getString(R.string.projects_error_enter_name)
        if (!isValidProjectFolderName(cleanFolder)) return context.getString(R.string.projects_error_single_folder)
        if (cleanFolder in existingFolders) return context.getString(R.string.projects_error_folder_belongs)
        return null
    }

    private fun isValidProjectFolderName(folder: String): Boolean {
        if (folder.isEmpty() || folder == "." || folder == "..") return false
        return hasOnlySafeFolderChars(folder)
    }

    private fun hasOnlySafeFolderChars(folder: String): Boolean {
        for (ch in folder) {
            if (isInvalidFolderChar(ch)) return false
        }
        return true
    }

    private fun isInvalidFolderChar(ch: Char): Boolean = ch == '/' || ch == '\\' || ch.isISOControl()

    private fun extractProjectFolder(cwd: String): String? {
        if (!cwd.startsWith("/projects/")) return null
        val folder = cwd.removePrefix("/projects/")
        return if (isSingleSegment(folder)) folder else null
    }

    private fun isSingleSegment(segment: String): Boolean = segment.isNotEmpty() && '/' !in segment

    private fun readStoredProjects(preferences: SharedPreferences): Result<List<StoredProject>, String> =
        captureResult(::readProjectsError) { decodeStoredProjects(preferences) }

    private fun decodeStoredProjects(preferences: SharedPreferences): List<StoredProject> =
        appJson.decodeFromString(preferences.getString("items", "[]") ?: "[]")

    private fun findProjectIndex(items: List<StoredProject>, folder: String): Int {
        for (i in items.indices) {
            if (items[i].folder == folder) return i
        }
        return -1
    }

    private fun normalizeProjectSessionId(item: StoredProject): StoredProject =
        item.copy(sessionId = blankToNull(item.sessionId))

    private fun blankToNull(value: String?): String? =
        if (value != null && value.isNotBlank()) value else null

    private fun readProjectsError(error: Exception): String = error.message ?: context.getString(R.string.projects_error_read)

    private fun saveProjectsError(error: Exception): String = error.message ?: context.getString(R.string.projects_error_save)

    private fun ensureChatSessionIdLocked(): Result<String, String> =
        captureResult(::readChatIdentityError) { ensureChatSessionIdInPreferences() }.getOrElse { Result.Failure(it) }

    private fun ensureChatSessionIdInPreferences(): Result<String, String> {
        val preferences = chatPreferences()
        val existing = blankToNull(preferences.getString("session-id", null))
        if (existing != null) return Result.Success(existing)
        return createChatSessionId(preferences)
    }

    private fun createChatSessionId(preferences: SharedPreferences): Result<String, String> {
        val id = UUID.randomUUID().toString()
        val saved = preferences.commitChanges(context.getString(R.string.projects_error_save_chat_identity)) { putString("session-id", id) }
        return if (saved is Result.Failure) saved else Result.Success(id)
    }

    private fun readChatIdentityError(error: Exception): String = error.message ?: context.getString(R.string.projects_error_read_chat_identity)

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
        return captureResult({ it.message ?: context.getString(R.string.projects_error_create_folder) }) {
            Files.createDirectories(root.toPath())
            try {
                Files.createDirectory(directory.toPath())
            } catch (_: FileAlreadyExistsException) {
                return Result.Failure(context.getString(R.string.projects_error_folder_exists))
            }
            directory
        }
    }

    private fun ensureDirectoryLocked(folder: String): Result<File, String> {
        val directory = checkedDirectoryLocked(folder).getOrElse { return Result.Failure(it) }
        return captureResult({ it.message ?: context.getString(R.string.projects_error_create_folder) }) {
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure(context.getString(R.string.projects_error_create_folder))
            directory
        }
    }

    private fun checkedDirectoryLocked(folder: String): Result<File, String> =
        captureResult(::readProjectFolderError) { resolveCheckedDirectory(folder) }.getOrElse { Result.Failure(it) }

    private fun resolveCheckedDirectory(folder: String): Result<File, String> {
        if (Files.isSymbolicLink(root.toPath())) return Result.Failure(context.getString(R.string.projects_error_root_symlink))
        val directory = File(root, folder)
        return validateProjectDirectory(directory)
    }

    private fun validateProjectDirectory(directory: File): Result<File, String> {
        if (isOutsideProjectsRoot(directory)) return Result.Failure(context.getString(R.string.projects_error_folder_outside_root))
        return Result.Success(directory)
    }

    private fun isOutsideProjectsRoot(directory: File): Boolean {
        if (directory.canonicalFile.parentFile != root.canonicalFile) return true
        return Files.isSymbolicLink(directory.toPath())
    }

    private fun readProjectFolderError(error: Exception): String = error.message ?: context.getString(R.string.projects_error_read_folder)

    private fun projectPreferences() = context.getSharedPreferences("linux-projects", Context.MODE_PRIVATE)
    private fun chatPreferences() = context.getSharedPreferences("agent-environment", Context.MODE_PRIVATE)

    private fun folderSessions(): Result<MutableMap<String, String>, String> {
        val loaded = loadedFolderSessions
        if (loaded != null) return Result.Success(loaded)
        return loadAndCacheFolderSessions()
    }

    private fun loadAndCacheFolderSessions(): Result<MutableMap<String, String>, String> {
        val result = captureResult(::readFolderSessionsError) { readFolderSessionsFile() }
        if (result is Result.Success) loadedFolderSessions = result.value
        return result
    }

    private fun readFolderSessionsFile(): MutableMap<String, String> {
        if (!hasFolderSessionsFile()) return mutableMapOf()
        return folderSessionsFile.openRead().use {
            appJson.decodeFromString<Map<String, String>>(it.readBytes().toString(Charsets.UTF_8)).toMutableMap()
        }
    }

    private fun hasFolderSessionsFile(): Boolean {
        if (folderSessionsFile.baseFile.exists()) return true
        return File(folderSessionsFile.baseFile.path + ".bak").exists()
    }

    private fun readFolderSessionsError(error: Exception): String = error.message ?: context.getString(R.string.projects_error_read_folder_sessions)

    private fun saveFolderSessions(ids: Map<String, String>): Result<Unit, String> {
        folderSessionsFile.baseFile.parentFile?.mkdirs()
        return folderSessionsFile.writeAtomically({ it.message ?: context.getString(R.string.projects_error_save_folder_sessions) }) { output ->
            output.write(appJson.encodeToString(ids).toByteArray(Charsets.UTF_8))
        }
    }
}
