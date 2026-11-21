package com.zoffl.mybot.gateway.backup

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
private data class BackupMetadata(
    val projects: List<Project>,
    val selectedFolder: String?,
    val defaultSessionId: String?,
)

class BackupArchive(
    private val app: Application,
    private val storage: AgentStorage,
    private val projects: ProjectStore,
    private val identities: ChatIdentityStore,
    private val dispatcher: CoroutineDispatcher,
) {
    suspend fun write(output: File): Result<Unit, String> = withContext(dispatcher) {
        captureResult({ it.message ?: "Could not create the backup archive." }) {
            stage(output)
        }.getOrElse { Result.Failure(it) }
    }

    private suspend fun stage(output: File): Result<Unit, String> {
        val records = projects.saved().getOrElse { return Result.Failure(it) }
        val defaultId = identities.saved().getOrElse { return Result.Failure(it) }
        if (records.projects.any { !safeName(it.folder) } || records.selectedFolder?.let { !safeName(it) } == true) {
            return Result.Failure("Invalid project folder in backup metadata.")
        }
        if (defaultId?.let { !safeName(it) } == true || records.projects.any { it.sessionId?.let { id -> !safeName(id) } == true }) {
            return Result.Failure("Invalid conversation ID in backup metadata.")
        }
        val root = storage.root.toPath()
        val files = app.filesDir.toPath()
        val linux = files.resolve("linux")
        if (root != linux.resolve("data") || listOf(files, linux, root).any { attributes(it)?.isDirectory == false }) {
            return Result.Failure("Invalid backup source directory.")
        }
        if (output.parentFile != app.cacheDir || attributes(app.cacheDir.toPath())?.isDirectory != true ||
            attributes(output.toPath())?.isRegularFile != true) return Result.Failure("Invalid archive destination.")

        val scratch = Files.createTempDirectory(app.cacheDir.toPath(), "backup-stage-")
        return finishWith({
            Files.newDirectoryStream(scratch).use { entries -> entries.forEach { Files.delete(it) } }
            Files.delete(scratch)
        }) {
            val staged = scratch.resolve("archive.zip")
            val metadata = BackupMetadata(records.projects, records.selectedFolder, defaultId)
            val archive = ZipOutputStream(Files.newOutputStream(staged).buffered())
            val written = finishWith(archive::close) contents@{
                archive.putNextEntry(ZipEntry("projects.json"))
                archive.write(appJson.encodeToString(metadata).toByteArray(Charsets.UTF_8))
                archive.closeEntry()
                for (name in listOf("sessions", "projects", "workspace")) {
                    val directory = root.resolve(name)
                    val attrs = attributes(directory)
                    if (attrs != null && !attrs.isDirectory) return@contents Result.Failure("Invalid backup source directory.")
                    val result = writeDirectory(directory, name, attrs != null, archive, scratch)
                    if (result is Result.Failure) return@contents result
                }
                Result.Success(Unit)
            }
            if (written is Result.Failure) written else {
                currentCoroutineContext().ensureActive()
                Files.move(staged, output.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                Result.Success(Unit)
            }
        }
    }

    private suspend fun writeDirectory(
        directory: Path, name: String, exists: Boolean, archive: ZipOutputStream, scratch: Path,
    ): Result<Unit, String> {
        val context = currentCoroutineContext()
        context.ensureActive()
        archive.putNextEntry(ZipEntry("$name/"))
        archive.closeEntry()
        if (!exists) return Result.Success(Unit)
        val files = mutableListOf<Path>()
        val directories = mutableListOf<Path>()
        val databases = mutableSetOf<Path>()
        Files.newDirectoryStream(directory).use { children ->
            for (child in children) {
                context.ensureActive()
                val filename = child.fileName.toString()
                if (!safeName(filename)) return Result.Failure("Invalid path in backup source.")
                val attrs = Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!attrs.isDirectory && !attrs.isRegularFile) return Result.Failure("Backup sources must be regular files or directories.")
                if (name.substringBefore('/') == "sessions" && credentialCopy(filename)) continue
                if (attrs.isDirectory) directories.add(child) else {
                    files.add(child)
                    if (isDatabase(child)) databases.add(child)
                }
            }
        }
        val sidecars = databases.flatMap { database ->
            listOf("-journal", "-wal", "-shm").map { database.resolveSibling("${database.fileName}$it") }
        }.toSet()
        for (file in files) {
            if (file in sidecars) continue
            archive.putNextEntry(ZipEntry("$name/${file.fileName}"))
            if (file in databases) {
                writeDatabase(file, archive, scratch).getOrElse { return Result.Failure(it) }
            } else copy(file, archive)
            archive.closeEntry()
        }
        for (child in directories) {
            writeDirectory(child, "$name/${child.fileName}", true, archive, scratch).getOrElse { return Result.Failure(it) }
        }
        return Result.Success(Unit)
    }

    private suspend fun writeDatabase(database: Path, archive: ZipOutputStream, scratch: Path): Result<Unit, String> {
        val snapshot = scratch.resolve("snapshot.db")
        Files.newOutputStream(snapshot).use { copy(database, it) }
        for (suffix in listOf("-wal", "-journal")) {
            val source = database.resolveSibling("${database.fileName}$suffix")
            val attrs = attributes(source) ?: continue
            if (!attrs.isRegularFile) return Result.Failure("Invalid database sidecar.")
            Files.newOutputStream(scratch.resolve("snapshot.db$suffix")).use { copy(source, it) }
        }
        val params = SQLiteDatabase.OpenParams.Builder().addOpenFlags(SQLiteDatabase.NO_LOCALIZED_COLLATORS)
            .setJournalMode("DELETE").build()
        val complete = SQLiteDatabase.openDatabase(snapshot.toFile(), params).use { db ->
            db.rawQuery("PRAGMA journal_mode=DELETE", null).use { cursor ->
                cursor.moveToFirst() && cursor.getString(0).equals("delete", ignoreCase = true)
            }
        }
        if (!complete) return Result.Failure("Could not finish the database snapshot.")
        copy(snapshot, archive)
        Files.newDirectoryStream(scratch, "snapshot.db*").use { entries -> entries.forEach { Files.delete(it) } }
        return Result.Success(Unit)
    }

    private inline fun finishWith(cleanup: () -> Unit, action: () -> Result<Unit, String>): Result<Unit, String> {
        val finished: Result<Unit, String>
        val result = try {
            action()
        } finally {
            finished = captureResult({ it.message ?: "Could not finish the backup archive." }, cleanup)
        }
        return if (result is Result.Failure) result else finished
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

    private fun safeName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() } &&
            !(name.length >= 2 && name[0].isLetter() && name[1] == ':')

    private val credentialNames = setOf("auth.json", "backup-connection.json", "adb-identity.p12", "screen-credential", "search.json")

    private fun credentialCopy(name: String): Boolean =
        credentialNames.any { name == it || name.startsWith("$it.") || name == "$it~" }
}
