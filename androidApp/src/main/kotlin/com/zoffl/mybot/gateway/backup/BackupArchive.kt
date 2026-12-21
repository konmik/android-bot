package com.zoffl.mybot.gateway.backup

import com.zoffl.mybot.util.AppDispatchers
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

data class BackupArtifact(val name: String)

@Serializable
private data class BackupProjectEntry(val name: String, val folder: String, val sessionId: String? = null)

@Serializable
private data class BackupMetadata(
    val projects: List<BackupProjectEntry>,
    val selectedFolder: String?,
    val defaultSessionId: String?,
)

class BackupArchive(
    private val app: Application,
    private val storage: AgentStorage,
    private val projects: ProjectStore,
    private val dispatchers: AppDispatchers,
) {
    private class StagedOutput(var file: File? = null, var published: Boolean = false)

    private class ScannedDirectory(
        val files: MutableList<Path> = mutableListOf(),
        val directories: MutableList<Path> = mutableListOf(),
        val databases: MutableSet<Path> = mutableSetOf(),
    )

    suspend fun create(): Result<BackupArtifact, String> = withContext(dispatchers.io) {
        createSafely()
    }

    suspend fun remove(artifact: BackupArtifact): Result<Unit, String> = withContext(NonCancellable + dispatchers.io) {
        captureResult("Could not remove the backup file.") {
            Files.deleteIfExists(File(app.cacheDir, artifact.name).toPath())
        }.map { }
    }

    private suspend fun createSafely(): Result<BackupArtifact, String> =
        captureResult(::createArchiveError) { createArchive() }.getOrElse { Result.Failure(it) }

    private fun createArchiveError(error: Exception): String = error.message ?: "Could not create the backup archive."

    private fun finishArchiveError(error: Exception): String = error.message ?: "Could not finish the backup archive."

    private suspend fun createArchive(): Result<BackupArtifact, String> {
        val metadata = loadBackupMetadata()
        if (metadata is Result.Failure) return metadata
        val root = validateBackupSources()
        if (root is Result.Failure) return root
        return stageAndPublish((metadata as Result.Success).value, (root as Result.Success).value)
    }

    private suspend fun loadBackupMetadata(): Result<BackupMetadata, String> {
        val records = projects.saved()
        if (records is Result.Failure) return records
        val defaultId = projects.savedChatSessionId()
        if (defaultId is Result.Failure) return defaultId
        return buildValidatedMetadata((records as Result.Success).value, (defaultId as Result.Success).value)
    }

    private fun buildValidatedMetadata(
        records: StoredProjectsSnapshot,
        defaultId: String?,
    ): Result<BackupMetadata, String> {
        if (hasInvalidProjectFolders(records)) return Result.Failure("Invalid project folder in backup metadata.")
        if (hasInvalidSessionIds(records, defaultId)) return Result.Failure("Invalid conversation ID in backup metadata.")
        val entries = records.projects.map { BackupProjectEntry(it.name, it.folder, it.sessionId) }
        return Result.Success(BackupMetadata(entries, records.selectedFolder, defaultId))
    }

    private fun hasInvalidProjectFolders(records: StoredProjectsSnapshot): Boolean {
        if (isInvalidOptionalName(records.selectedFolder)) return true
        for (project in records.projects) {
            if (!safeName(project.folder)) return true
        }
        return false
    }

    private fun hasInvalidSessionIds(
        records: StoredProjectsSnapshot,
        defaultId: String?,
    ): Boolean {
        if (isInvalidOptionalName(defaultId)) return true
        for (project in records.projects) {
            if (isInvalidOptionalName(project.sessionId)) return true
        }
        return false
    }

    private fun isInvalidOptionalName(name: String?): Boolean = name != null && !safeName(name)

    private fun validateBackupSources(): Result<Path, String> {
        val root = storage.dataDirectory().toPath()
        if (isInvalidSourceRoot(root)) return Result.Failure("Invalid backup source directory.")
        return validateArchiveDestination(root)
    }

    private fun isInvalidSourceRoot(root: Path): Boolean {
        val files = app.filesDir.toPath()
        val linux = files.resolve("linux")
        if (root != linux.resolve("data")) return true
        return hasNonDirectory(listOf(files, linux, root))
    }

    private fun validateArchiveDestination(root: Path): Result<Path, String> =
        if (isDirectoryPath(app.cacheDir.toPath())) Result.Success(root) else Result.Failure("Invalid archive destination.")

    private fun isDirectoryPath(path: Path): Boolean {
        val attrs = attributes(path) ?: return false
        return attrs.isDirectory
    }

    private fun hasNonDirectory(paths: List<Path>): Boolean {
        for (path in paths) {
            if (attributes(path)?.isDirectory == false) return true
        }
        return false
    }

    private suspend fun stageAndPublish(metadata: BackupMetadata, root: Path): Result<BackupArtifact, String> {
        val scratch = Files.createTempDirectory(app.cacheDir.toPath(), "backup-stage-")
        val state = StagedOutput()
        return try {
            val result = finishWith({ cleanupScratch(scratch) }) {
                writeAndMoveArchive(metadata, root, scratch, state)
            }
            if (result is Result.Success) state.published = true
            result
        } finally {
            deleteUnpublished(state)
        }
    }

    private fun deleteUnpublished(state: StagedOutput) {
        if (state.published) return
        val file = state.file ?: return
        captureResult({}) { Files.deleteIfExists(file.toPath()) }.handleFailure { }
    }

    private suspend fun writeAndMoveArchive(
        metadata: BackupMetadata,
        root: Path,
        scratch: Path,
        state: StagedOutput,
    ): Result<BackupArtifact, String> {
        val staged = scratch.resolve("archive.zip")
        val written = writeZipFile(staged, metadata, root, scratch)
        if (written is Result.Failure) return written
        return publishArchive(staged, state)
    }

    private suspend fun writeZipFile(
        staged: Path,
        metadata: BackupMetadata,
        root: Path,
        scratch: Path,
    ): Result<Unit, String> {
        val archive = ZipOutputStream(Files.newOutputStream(staged).buffered())
        return finishWith({ closeArchive(archive) }) {
            writeArchiveContents(archive, metadata, root, scratch)
        }
    }

    private fun closeArchive(archive: ZipOutputStream): Result<Unit, String> =
        captureResult(::finishArchiveError, archive::close)

    private suspend fun writeArchiveContents(
        archive: ZipOutputStream,
        metadata: BackupMetadata,
        root: Path,
        scratch: Path,
    ): Result<Unit, String> {
        archive.putNextEntry(ZipEntry("projects.json"))
        archive.write(appJson.encodeToString(metadata).toByteArray(Charsets.UTF_8))
        archive.closeEntry()
        return writeTopDirectories(root, archive, scratch)
    }

    private suspend fun writeTopDirectories(
        root: Path,
        archive: ZipOutputStream,
        scratch: Path,
    ): Result<Unit, String> {
        for (name in topDirectories) {
            val result = writeTopDirectory(root, name, archive, scratch)
            if (result is Result.Failure) return result
        }
        return Result.Success(Unit)
    }

    private suspend fun writeTopDirectory(
        root: Path,
        name: String,
        archive: ZipOutputStream,
        scratch: Path,
    ): Result<Unit, String> {
        val directory = root.resolve(name)
        val attrs = attributes(directory)
        if (attrs != null && !attrs.isDirectory) return Result.Failure("Invalid backup source directory.")
        return writeDirectory(directory, name, attrs != null, archive, scratch)
    }

    private suspend fun publishArchive(staged: Path, state: StagedOutput): Result<BackupArtifact, String> {
        currentCoroutineContext().ensureActive()
        val target = File.createTempFile("backup-", ".zip", app.cacheDir)
        state.file = target
        Files.move(staged, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        return Result.Success(BackupArtifact(target.name))
    }

    private fun cleanupScratch(scratch: Path): Result<Unit, String> {
        var firstError: String? = null
        val walked = captureResult(::finishArchiveError) {
            firstError = deleteScratchChildren(scratch, firstError)
            firstError = recordFirstError(firstError, deletePathForArchive(scratch))
        }
        firstError = recordFirstError(firstError, walked)
        return firstError?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    private fun deleteScratchChildren(scratch: Path, initialError: String?): String? {
        var firstError = initialError
        Files.newDirectoryStream(scratch).use { entries ->
            for (entry in entries) {
                firstError = recordFirstError(firstError, deletePathForArchive(entry))
            }
        }
        return firstError
    }

    private fun deletePathForArchive(path: Path): Result<Boolean, String> =
        captureResult(::finishArchiveError) { Files.deleteIfExists(path) }

    private fun recordFirstError(current: String?, result: Result<*, String>): String? {
        if (current != null) return current
        return if (result is Result.Failure) result.error else null
    }

    private suspend fun writeDirectory(
        directory: Path, name: String, exists: Boolean, archive: ZipOutputStream, scratch: Path,
    ): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        archive.putNextEntry(ZipEntry("$name/"))
        archive.closeEntry()
        if (!exists) return Result.Success(Unit)
        val scanned = scanDirectory(directory, name)
        if (scanned is Result.Failure) return scanned
        val entries = (scanned as Result.Success).value
        val filesWritten = writeDirectoryFiles(name, entries, archive, scratch)
        if (filesWritten is Result.Failure) return filesWritten
        return writeSubdirectories(name, entries.directories, archive, scratch)
    }

    private suspend fun scanDirectory(directory: Path, name: String): Result<ScannedDirectory, String> {
        val context = currentCoroutineContext()
        val scanned = ScannedDirectory()
        Files.newDirectoryStream(directory).use { children ->
            for (child in children) {
                context.ensureActive()
                val error = classifyChild(child, name, scanned)
                if (error != null) return Result.Failure(error)
            }
        }
        return Result.Success(scanned)
    }

    private fun classifyChild(child: Path, name: String, scanned: ScannedDirectory): String? {
        val filename = child.fileName.toString()
        if (!safeName(filename)) return "Invalid path in backup source."
        val attrs = Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isDirectory && !attrs.isRegularFile) return "Backup sources must be regular files or directories."
        if (isExcludedSessionFile(name, filename)) return null
        addScannedEntry(child, attrs.isDirectory, scanned)
        return null
    }

    private fun isExcludedSessionFile(name: String, filename: String): Boolean =
        name.substringBefore('/') == "sessions" && credentialCopy(filename)

    private fun addScannedEntry(child: Path, isDirectory: Boolean, scanned: ScannedDirectory) {
        if (isDirectory) {
            scanned.directories.add(child)
        } else {
            scanned.files.add(child)
            if (isDatabase(child)) scanned.databases.add(child)
        }
    }

    private fun databaseSidecars(databases: Set<Path>): Set<Path> {
        val sidecars = mutableSetOf<Path>()
        for (database in databases) {
            addDatabaseSidecars(database, sidecars)
        }
        return sidecars
    }

    private fun addDatabaseSidecars(database: Path, sidecars: MutableSet<Path>) {
        for (suffix in sidecarSuffixes) {
            sidecars.add(database.resolveSibling("${database.fileName}$suffix"))
        }
    }

    private suspend fun writeDirectoryFiles(
        name: String,
        scanned: ScannedDirectory,
        archive: ZipOutputStream,
        scratch: Path,
    ): Result<Unit, String> {
        val sidecars = databaseSidecars(scanned.databases)
        for (file in scanned.files) {
            if (file in sidecars) continue
            val written = writeDirectoryFile(name, file, file in scanned.databases, archive, scratch)
            if (written is Result.Failure) return written
        }
        return Result.Success(Unit)
    }

    private suspend fun writeDirectoryFile(
        name: String,
        file: Path,
        isDb: Boolean,
        archive: ZipOutputStream,
        scratch: Path,
    ): Result<Unit, String> {
        archive.putNextEntry(ZipEntry("$name/${file.fileName}"))
        val result = writeEntryPayload(file, isDb, archive, scratch)
        if (result is Result.Failure) return result
        archive.closeEntry()
        return Result.Success(Unit)
    }

    private suspend fun writeEntryPayload(
        file: Path,
        isDb: Boolean,
        archive: ZipOutputStream,
        scratch: Path,
    ): Result<Unit, String> {
        if (isDb) return writeDatabase(file, archive, scratch)
        copy(file, archive)
        return Result.Success(Unit)
    }

    private suspend fun writeSubdirectories(
        name: String,
        directories: List<Path>,
        archive: ZipOutputStream,
        scratch: Path,
    ): Result<Unit, String> {
        for (child in directories) {
            val result = writeDirectory(child, "$name/${child.fileName}", true, archive, scratch)
            if (result is Result.Failure) return result
        }
        return Result.Success(Unit)
    }

    private suspend fun writeDatabase(database: Path, archive: ZipOutputStream, scratch: Path): Result<Unit, String> {
        val snapshot = scratch.resolve("snapshot.db")
        return try {
            val copied = copyDatabaseWithSidecars(database, snapshot, scratch)
            if (copied is Result.Failure) return copied
            if (!finalizeDatabaseSnapshot(snapshot)) return Result.Failure("Could not finish the database snapshot.")
            copy(snapshot, archive)
            Result.Success(Unit)
        } finally {
            deleteDatabaseSnapshots(scratch)
        }
    }

    private suspend fun copyDatabaseWithSidecars(database: Path, snapshot: Path, scratch: Path): Result<Unit, String> {
        Files.newOutputStream(snapshot).use { copy(database, it) }
        for (suffix in journalSidecarSuffixes) {
            val result = copyDatabaseSidecar(database, suffix, scratch)
            if (result is Result.Failure) return result
        }
        return Result.Success(Unit)
    }

    private suspend fun copyDatabaseSidecar(database: Path, suffix: String, scratch: Path): Result<Unit, String> {
        val source = database.resolveSibling("${database.fileName}$suffix")
        val attrs = attributes(source) ?: return Result.Success(Unit)
        if (!attrs.isRegularFile) return Result.Failure("Invalid database sidecar.")
        Files.newOutputStream(scratch.resolve("snapshot.db$suffix")).use { copy(source, it) }
        return Result.Success(Unit)
    }

    private fun finalizeDatabaseSnapshot(snapshot: Path): Boolean {
        val params = SQLiteDatabase.OpenParams.Builder().addOpenFlags(SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .setJournalMode("DELETE").build()
        return SQLiteDatabase.openDatabase(snapshot.toFile(), params).use { db ->
            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { cursor ->
                cursor.moveToFirst() && cursor.getString(0).equals("delete", ignoreCase = true)
            }
        }
    }

    private fun deleteDatabaseSnapshots(scratch: Path) {
        captureResult({}) {
            Files.newDirectoryStream(scratch, "snapshot.db*").use { entries ->
                for (entry in entries) {
                    captureResult({}) { Files.deleteIfExists(entry) }.handleFailure { }
                }
            }
        }.handleFailure { }
    }

    private suspend fun <T> finishWith(
        cleanup: () -> Result<Unit, String>,
        action: suspend () -> Result<T, String>,
    ): Result<T, String> {
        val finished: Result<Unit, String>
        val result = try { action() } finally { finished = cleanup() }
        return combineCleanup(result, finished)
    }

    private fun <T> combineCleanup(result: Result<T, String>, finished: Result<Unit, String>): Result<T, String> {
        if (result is Result.Failure) return result
        if (finished is Result.Failure) return finished
        return result
    }

    private fun isDatabase(file: Path): Boolean = Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
        val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        input.readNBytes(header.size).contentEquals(header)
    }

    private suspend fun copy(source: Path, destination: OutputStream) {
        val context = currentCoroutineContext()
        Files.newInputStream(source, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                context.ensureActive()
                val size = input.read(buffer)
                if (size == -1) break
                destination.write(buffer, 0, size)
            }
        }
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun safeName(name: String): Boolean {
        if (isBlankOrDot(name)) return false
        if (hasDrivePrefix(name)) return false
        return hasOnlySafeChars(name)
    }

    private fun isBlankOrDot(name: String): Boolean = name.isBlank() || name == "." || name == ".."

    private fun hasDrivePrefix(name: String): Boolean =
        name.length >= 2 && name[0].isLetter() && name[1] == ':'

    private fun hasOnlySafeChars(name: String): Boolean {
        for (ch in name) {
            if (isUnsafeChar(ch)) return false
        }
        return true
    }

    private fun isUnsafeChar(ch: Char): Boolean = ch == '/' || ch == '\\' || ch.isISOControl()

    private val topDirectories = listOf("sessions", "projects", "workspace")
    private val sidecarSuffixes = listOf("-journal", "-wal", "-shm")
    private val journalSidecarSuffixes = listOf("-wal", "-journal")
    private val credentialNames = setOf("auth.json", "backup-connection.json", "adb-identity.p12", "screen-credential", "search.json")

    private fun credentialCopy(name: String): Boolean {
        for (credential in credentialNames) {
            if (matchesCredentialName(name, credential)) return true
        }
        return false
    }

    private fun matchesCredentialName(name: String, credential: String): Boolean =
        name == credential || name.startsWith("$credential.") || name == "$credential~"
}
