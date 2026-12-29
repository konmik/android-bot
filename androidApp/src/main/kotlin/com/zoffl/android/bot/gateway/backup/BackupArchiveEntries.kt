package com.zoffl.android.bot.gateway.backup

import android.database.sqlite.SQLiteDatabase
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

private val sidecarSuffixes = listOf("-journal", "-wal", "-shm")
private val journalSidecarSuffixes = listOf("-wal", "-journal")
private val credentialNames = setOf("auth.json", "backup-connection.json", "adb-identity.p12", "screen-credential", "search.json")

private class ScannedDirectory(
    val files: MutableList<Path> = mutableListOf(),
    val directories: MutableList<Path> = mutableListOf(),
    val databases: MutableSet<Path> = mutableSetOf(),
)

fun writeBackupDirectory(
    directory: Path,
    name: String,
    exists: Boolean,
    archive: ZipOutputStream,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    context.ensureActive()
    archive.putNextEntry(ZipEntry("$name/"))
    archive.closeEntry()
    if (!exists) return Result.Success(Unit)
    val scanned = scanDirectory(directory, name, context)
    if (scanned is Result.Failure) return scanned
    val entries = (scanned as Result.Success).value
    val filesWritten = writeDirectoryFiles(name, entries, archive, scratch, context)
    if (filesWritten is Result.Failure) return filesWritten
    return writeSubdirectories(name, entries.directories, archive, scratch, context)
}

private fun scanDirectory(directory: Path, name: String, context: CoroutineContext): Result<ScannedDirectory, String> {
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
    if (!isSafeBackupName(filename)) return "Invalid path in backup source."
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

private fun writeDirectoryFiles(
    name: String,
    scanned: ScannedDirectory,
    archive: ZipOutputStream,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    val sidecars = databaseSidecars(scanned.databases)
    for (file in scanned.files) {
        if (file in sidecars) continue
        val written = writeDirectoryFile(name, file, file in scanned.databases, archive, scratch, context)
        if (written is Result.Failure) return written
    }
    return Result.Success(Unit)
}

private fun writeDirectoryFile(
    name: String,
    file: Path,
    isDb: Boolean,
    archive: ZipOutputStream,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    archive.putNextEntry(ZipEntry("$name/${file.fileName}"))
    val result = writeEntryPayload(file, isDb, archive, scratch, context)
    if (result is Result.Failure) return result
    archive.closeEntry()
    return Result.Success(Unit)
}

private fun writeEntryPayload(
    file: Path,
    isDb: Boolean,
    archive: ZipOutputStream,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    if (isDb) return writeDatabase(file, archive, scratch, context)
    copy(file, archive, context)
    return Result.Success(Unit)
}

private fun writeSubdirectories(
    name: String,
    directories: List<Path>,
    archive: ZipOutputStream,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    for (child in directories) {
        val result = writeBackupDirectory(child, "$name/${child.fileName}", true, archive, scratch, context)
        if (result is Result.Failure) return result
    }
    return Result.Success(Unit)
}

private fun writeDatabase(
    database: Path,
    archive: ZipOutputStream,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    val snapshot = scratch.resolve("snapshot.db")
    return try {
        val copied = copyDatabaseWithSidecars(database, snapshot, scratch, context)
        if (copied is Result.Failure) return copied
        if (!finalizeDatabaseSnapshot(snapshot)) return Result.Failure("Could not finish the database snapshot.")
        copy(snapshot, archive, context)
        Result.Success(Unit)
    } finally {
        deleteDatabaseSnapshots(scratch)
    }
}

private fun copyDatabaseWithSidecars(
    database: Path,
    snapshot: Path,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    Files.newOutputStream(snapshot).use { copy(database, it, context) }
    for (suffix in journalSidecarSuffixes) {
        val result = copyDatabaseSidecar(database, suffix, scratch, context)
        if (result is Result.Failure) return result
    }
    return Result.Success(Unit)
}

private fun copyDatabaseSidecar(
    database: Path,
    suffix: String,
    scratch: Path,
    context: CoroutineContext,
): Result<Unit, String> {
    val source = database.resolveSibling("${database.fileName}$suffix")
    val attrs = backupFileAttributes(source) ?: return Result.Success(Unit)
    if (!attrs.isRegularFile) return Result.Failure("Invalid database sidecar.")
    Files.newOutputStream(scratch.resolve("snapshot.db$suffix")).use { copy(source, it, context) }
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

inline fun <T> runUninterrupted(action: () -> T): T {
    val interrupted = Thread.interrupted()
    return try {
        action()
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private fun deleteDatabaseSnapshots(scratch: Path) = runUninterrupted {
    captureResult({}) {
        Files.newDirectoryStream(scratch, "snapshot.db*").use { entries ->
            for (entry in entries) {
                captureResult({}) { Files.deleteIfExists(entry) }.handleFailure { }
            }
        }
    }.handleFailure { }
}

private fun isDatabase(file: Path): Boolean = Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
    val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    input.readNBytes(header.size).contentEquals(header)
}

private fun copy(source: Path, destination: OutputStream, context: CoroutineContext) {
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

fun backupFileAttributes(path: Path): BasicFileAttributes? = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
} catch (_: NoSuchFileException) {
    null
}

fun isSafeBackupName(name: String): Boolean {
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

private fun credentialCopy(name: String): Boolean {
    for (credential in credentialNames) {
        if (matchesCredentialName(name, credential)) return true
    }
    return false
}

private fun matchesCredentialName(name: String, credential: String): Boolean =
    name == credential || name.startsWith("$credential.") || name == "$credential~"
