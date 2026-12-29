package com.zoffl.android.bot.gateway.backup

import android.app.Application
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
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

    private val topDirectories = listOf("sessions", "projects", "workspace")

    suspend fun create(): Result<BackupArtifact, String> = withContext(dispatchers.io) {
        createSafely()
    }

    suspend fun remove(artifact: BackupArtifact): Result<Unit, String> = withContext(NonCancellable + dispatchers.io) {
        captureResult("Could not remove the backup file.") {
            Files.deleteIfExists(File(app.cacheDir, artifact.name).toPath())
        }.map { }
    }

    private suspend fun createSafely(): Result<BackupArtifact, String> = try {
        createArchive()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(createArchiveError(error))
    }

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

    private fun hasInvalidProjectFolders(records: StoredProjectsSnapshot): Boolean =
        isInvalidOptionalName(records.selectedFolder) || records.projects.any { !isSafeBackupName(it.folder) }

    private fun hasInvalidSessionIds(
        records: StoredProjectsSnapshot,
        defaultId: String?,
    ): Boolean = isInvalidOptionalName(defaultId) || records.projects.any { isInvalidOptionalName(it.sessionId) }

    private fun isInvalidOptionalName(name: String?): Boolean = name != null && !isSafeBackupName(name)

    private fun validateBackupSources(): Result<Path, String> {
        val root = storage.dataDirectory().toPath()
        if (isInvalidSourceRoot(root)) return Result.Failure("Invalid backup source directory.")
        return validateArchiveDestination(root)
    }

    private fun isInvalidSourceRoot(root: Path): Boolean {
        val files = app.filesDir.toPath()
        val linux = files.resolve("linux")
        return root != linux.resolve("data") || hasNonDirectory(listOf(files, linux, root))
    }

    private fun validateArchiveDestination(root: Path): Result<Path, String> =
        if (isDirectoryPath(app.cacheDir.toPath())) Result.Success(root) else Result.Failure("Invalid archive destination.")

    private fun isDirectoryPath(path: Path): Boolean {
        val attrs = backupFileAttributes(path) ?: return false
        return attrs.isDirectory
    }

    private fun hasNonDirectory(paths: List<Path>): Boolean {
        for (path in paths) {
            if (backupFileAttributes(path)?.isDirectory == false) return true
        }
        return false
    }

    private suspend fun stageAndPublish(metadata: BackupMetadata, root: Path): Result<BackupArtifact, String> {
        val context = currentCoroutineContext()
        val scratch = runInterruptible(dispatchers.io) {
            Files.createTempDirectory(app.cacheDir.toPath(), "backup-stage-")
        }
        val state = StagedOutput()
        var written: Result<BackupArtifact, String>? = null
        val cleanup: Result<Unit, String>
        try {
            written = runInterruptible(dispatchers.io) {
                writeAndMoveArchive(metadata, root, scratch, state, context)
            }
            context.ensureActive()
        } finally {
            cleanup = finalizeStagedArchive(scratch, state, context.isActive, written)
        }
        return combineCleanup(written, cleanup)
    }

    private suspend fun finalizeStagedArchive(
        scratch: Path,
        state: StagedOutput,
        active: Boolean,
        written: Result<BackupArtifact, String>?,
    ): Result<Unit, String> = withContext(NonCancellable + dispatchers.io) {
        val scratchCleanup = cleanupScratch(scratch)
        if (shouldKeepPublishedArchive(active, written, scratchCleanup)) state.published = true
        deleteUnpublished(state)
        scratchCleanup
    }

    private fun shouldKeepPublishedArchive(
        active: Boolean,
        written: Result<BackupArtifact, String>?,
        scratchCleanup: Result<Unit, String>,
    ): Boolean = active && written is Result.Success && scratchCleanup is Result.Success

    private fun deleteUnpublished(state: StagedOutput) {
        if (state.published) return
        val file = state.file ?: return
        captureResult({}) { Files.deleteIfExists(file.toPath()) }.handleFailure { }
    }

    private fun writeAndMoveArchive(
        metadata: BackupMetadata,
        root: Path,
        scratch: Path,
        state: StagedOutput,
        context: CoroutineContext,
    ): Result<BackupArtifact, String> {
        val staged = scratch.resolve("archive.zip")
        val written = writeZipFile(staged, metadata, root, scratch, context)
        if (written is Result.Failure) return written
        return publishArchive(staged, state, context)
    }

    private fun writeZipFile(
        staged: Path,
        metadata: BackupMetadata,
        root: Path,
        scratch: Path,
        context: CoroutineContext,
    ): Result<Unit, String> {
        val archive = ZipOutputStream(Files.newOutputStream(staged).buffered())
        return finishWith({ closeArchive(archive) }) {
            writeArchiveContents(archive, metadata, root, scratch, context)
        }
    }

    private fun closeArchive(archive: ZipOutputStream): Result<Unit, String> =
        captureResult(::finishArchiveError, archive::close)

    private fun writeArchiveContents(
        archive: ZipOutputStream,
        metadata: BackupMetadata,
        root: Path,
        scratch: Path,
        context: CoroutineContext,
    ): Result<Unit, String> {
        archive.putNextEntry(ZipEntry("projects.json"))
        archive.write(appJson.encodeToString(metadata).toByteArray(Charsets.UTF_8))
        archive.closeEntry()
        return writeTopDirectories(root, archive, scratch, context)
    }

    private fun writeTopDirectories(
        root: Path,
        archive: ZipOutputStream,
        scratch: Path,
        context: CoroutineContext,
    ): Result<Unit, String> {
        for (name in topDirectories) {
            val result = writeTopDirectory(root, name, archive, scratch, context)
            if (result is Result.Failure) return result
        }
        return Result.Success(Unit)
    }

    private fun writeTopDirectory(
        root: Path,
        name: String,
        archive: ZipOutputStream,
        scratch: Path,
        context: CoroutineContext,
    ): Result<Unit, String> {
        val directory = root.resolve(name)
        val attrs = backupFileAttributes(directory)
        if (attrs != null && !attrs.isDirectory) return Result.Failure("Invalid backup source directory.")
        return writeBackupDirectory(directory, name, attrs != null, archive, scratch, context)
    }

    private fun publishArchive(
        staged: Path,
        state: StagedOutput,
        context: CoroutineContext,
    ): Result<BackupArtifact, String> {
        context.ensureActive()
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

    private fun <T> finishWith(
        cleanup: () -> Result<Unit, String>,
        action: () -> Result<T, String>,
    ): Result<T, String> {
        val finished: Result<Unit, String>
        val result = try { action() } finally { finished = runUninterrupted(cleanup) }
        return combineCleanup(result, finished)
    }

    private fun <T> combineCleanup(result: Result<T, String>, finished: Result<Unit, String>): Result<T, String> {
        if (result is Result.Failure) return result
        if (finished is Result.Failure) return finished
        return result
    }
}
