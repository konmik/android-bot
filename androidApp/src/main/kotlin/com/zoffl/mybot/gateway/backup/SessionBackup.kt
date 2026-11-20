package com.zoffl.mybot.gateway.backup

import android.app.Application
import android.util.Log
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.handleFailure
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.UserInfo
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.gateway.settings.BackupConnection
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

class SessionBackup(private val application: Application, ioDispatcher: CoroutineDispatcher) {
    private val uploads = ioDispatcher.limitedParallelism(1)

    suspend fun upload(connection: BackupConnection, projects: ProjectsState, defaultSessionId: String? = null): Result<String, String> =
        upload(connection) { source, archive -> createBackupArchive(source, archive, projects, defaultSessionId) }

    suspend fun upload(connection: BackupConnection, capture: suspend (File, File) -> Result<Unit, String>): Result<String, String> = withContext(uploads) {
        val target = connection.normalized()
        target.validationError()?.let { return@withContext Result.Failure(it) }
        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now())
        val archive = File(application.cacheDir, "backup-$timestamp-${UUID.randomUUID()}.zip")
        try {
            capture(application.filesDir, archive).handleFailure { return@withContext Result.Failure(it) }
            uploadSftp(target, archive).handleFailure { return@withContext Result.Failure(it) }
            Result.Success(archive.name)
        } finally {
            archive.delete()
        }
    }

    private fun uploadSftp(connection: BackupConnection, archive: File): Result<Unit, String> {
        return captureResult("Could not upload the backup.") {
        val knownHosts = File(application.noBackupFilesDir, "backup-known-hosts")
        knownHosts.createNewFile()
        val jsch = JSch().apply { setKnownHosts(knownHosts.absolutePath) }
        val host = if (connection.port.toInt() == 22) connection.host else "[${connection.host}]:${connection.port.toInt()}"
        val session = jsch.getSession(connection.username, connection.host, connection.port.toInt()).apply {
            setPassword(connection.password.toByteArray(Charsets.UTF_8))
            setConfig("StrictHostKeyChecking", "ask")
            setConfig("PreferredAuthentications", "password,keyboard-interactive")
            timeout = TIMEOUT_MILLIS
            userInfo = object : UserInfo {
                override fun getPassphrase(): String? = null
                override fun getPassword(): String = connection.password
                override fun promptPassword(message: String?): Boolean = false
                override fun promptPassphrase(message: String?): Boolean = false
                override fun promptYesNo(message: String?): Boolean = jsch.hostKeyRepository.getHostKey(host, null).isNullOrEmpty()
                override fun showMessage(message: String?) = Unit
            }
        }
        var channel: ChannelSftp? = null
        val temporaryName = "${archive.name}.part"
        var uploading = false
        try {
            session.connect(TIMEOUT_MILLIS)
            val connected = (session.openChannel("sftp") as ChannelSftp).apply { connect(TIMEOUT_MILLIS) }
            channel = connected
            connected.cd(connection.folder)
            uploading = true
            archive.inputStream().use { connected.put(it, temporaryName) }
            connected.rename(temporaryName, archive.name)
            uploading = false
        } finally {
            val cleanup = if (uploading) captureResult("Could not remove the incomplete backup.") { channel?.rm(temporaryName) } else Result.Success(Unit)
            channel?.disconnect()
            session.disconnect()
            cleanup.handleFailure { Log.w("SessionBackup", it) }
        }
    }

    }

    private companion object {
        const val TIMEOUT_MILLIS = 30_000
    }
}

fun createBackupArchive(filesDirectory: File, output: File, projects: ProjectsState, defaultSessionId: String? = null): Result<Unit, String> {
    val root = File(filesDirectory, "linux/data")
    val metadata = BackupMetadata(version = 2, runtime = "embedded-linux",
        selectedFolder = projects.selectedFolder, defaultSessionId = defaultSessionId,
        projects = projects.projects)
    val roots = listOf("sessions", "projects", "workspace").map { it to File(root, it) }
    return captureResult("Could not create the backup archive.") { ZipOutputStream(output.outputStream().buffered()).use { zip ->
        zip.putNextEntry(ZipEntry("projects.json"))
        zip.write(appJson.encodeToString(metadata).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        for ((name, root) in roots) {
            val parent = root.parentFile ?: return Result.Failure("Backup source is outside app storage.")
            if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(parent.toPath())) return Result.Failure("Backup cannot include symbolic links.")
            if (!root.canonicalFile.toPath().startsWith(filesDirectory.canonicalFile.toPath())) return Result.Failure("Backup source is outside app storage.")
            if (root.exists()) addBackupEntry(zip, root, "$name/", root.canonicalFile,
                sessionFiles = name == "sessions").handleFailure { return Result.Failure(it) }
        }
    } }
}

@Serializable
private data class BackupMetadata(
    val version: Int = 1,
    val runtime: String,
    val selectedFolder: String?,
    val defaultSessionId: String?,
    val projects: List<Project>,
)

private val sqliteSidecarSuffixes = listOf("-wal", "-shm", "-journal")

private fun excludeSessionEntry(file: File): Boolean =
    file.name in setOf("auth.json", "auth.json.bak", "auth.json.new", "auth.json.previous") ||
        sqliteSidecarSuffixes.any { file.name.endsWith(".sqlite$it") }

private fun hasSessionJournal(file: File): Boolean = file.extension == "sqlite" &&
    sqliteSidecarSuffixes.any { Files.exists(File(file.path + it).toPath(), NOFOLLOW_LINKS) }

private fun addBackupEntry(zip: ZipOutputStream, file: File, name: String, root: File, sessionFiles: Boolean = false, ancestors: Set<File> = emptySet()): Result<Unit, String> {
    if (sessionFiles && excludeSessionEntry(file)) return Result.Success(Unit)
    return captureResult("Could not read a backup entry.") {
    val source = file.canonicalFile
    if (!source.toPath().startsWith(root.toPath())) return Result.Failure("Backup cannot include symbolic links outside its source folders.")
    if (sessionFiles && excludeSessionEntry(source)) return Result.Success(Unit)
    if ('\\' in file.name) return Result.Failure("Backup encountered an unsupported file name.")
    if (!source.isDirectory && !source.isFile) return Result.Failure("Backup encountered an unreadable file.")
    if (source.isDirectory && source in ancestors) return Result.Failure("Backup cannot include symbolic link cycles.")
    zip.putNextEntry(ZipEntry(if (source.isDirectory) name.trimEnd('/') + "/" else name))
    if (source.isFile) {
        if (sessionFiles && hasSessionJournal(source)) return Result.Failure("A conversation database has pending journal files.")
        val before = Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!before.isRegularFile) return Result.Failure("Backup encountered an unreadable file.")
        val copied = source.inputStream().use { it.copyTo(zip) }
        val after = Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!after.isRegularFile || copied != before.size() || before.size() != after.size() ||
            before.lastModifiedTime() != after.lastModifiedTime() || before.fileKey() != after.fileKey() ||
            sessionFiles && hasSessionJournal(source)) return Result.Failure("A file changed during backup.")
    }
    zip.closeEntry()
    if (source.isDirectory) {
        val children = source.listFiles() ?: return Result.Failure("Could not read a backup folder.")
        children.sortedBy { it.name }.forEach { child -> addBackupEntry(zip, child, name.trimEnd('/') + "/" + child.name, root, sessionFiles, ancestors + source).handleFailure { return Result.Failure(it) } }
    }
    }
}
