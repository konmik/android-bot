package com.zoffl.mybot.gateway.backup

import android.app.Application
import android.util.Log
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.handleFailure
import android.database.sqlite.SQLiteDatabase
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.UserInfo
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.gateway.settings.BackupConnection
import java.io.File
import java.nio.file.Files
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

    suspend fun upload(connection: BackupConnection, projects: ProjectsState, defaultSessionId: String? = null): Result<String, String> = withContext(uploads) {
        val target = connection.normalized()
        target.validationError()?.let { return@withContext Result.Failure(it) }
        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now())
        val archive = File(application.cacheDir, "backup-$timestamp-${UUID.randomUUID()}.zip")
        try {
            createBackupArchive(application.filesDir, archive, projects, defaultSessionId).handleFailure { return@withContext Result.Failure(it) }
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
    val storage = AgentStorage(filesDirectory)
    val temporaryDirectory = output.absoluteFile.parentFile ?: return Result.Failure("Could not locate the backup folder.")
    val metadata = BackupMetadata(version = 2, runtime = "embedded-linux",
        selectedId = projects.selectedId, defaultSessionId = defaultSessionId,
        projects = projects.projects)
    val roots = listOf("sessions" to storage.sessions, "projects" to storage.projects, "workspace" to storage.workspace)
    return captureResult("Could not create the backup archive.") { ZipOutputStream(output.outputStream().buffered()).use { zip ->
        zip.putNextEntry(ZipEntry("projects.json"))
        zip.write(appJson.encodeToString(metadata).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        for ((name, root) in roots) {
            val parent = root.parentFile ?: return Result.Failure("Backup source is outside app storage.")
            if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(parent.toPath())) return Result.Failure("Backup cannot include symbolic links.")
            if (!root.canonicalFile.toPath().startsWith(filesDirectory.canonicalFile.toPath())) return Result.Failure("Backup source is outside app storage.")
            if (root.exists()) addBackupEntry(zip, root, "$name/", root.canonicalFile,
                databaseSnapshots = name == "sessions", temporaryDirectory = temporaryDirectory).handleFailure { return Result.Failure(it) }
        }
    } }
}

@Serializable
private data class BackupMetadata(
    val version: Int = 1,
    val runtime: String = "bundled",
    val selectedId: String?,
    val defaultSessionId: String?,
    val projects: List<Project>,
)

private fun addBackupEntry(zip: ZipOutputStream, file: File, name: String, root: File, databaseSnapshots: Boolean = false, temporaryDirectory: File, ancestors: Set<File> = emptySet()): Result<Unit, String> {
    if (databaseSnapshots && file.name in setOf("auth.json", "auth.json.bak", "auth.json.new", "auth.json.previous")) return Result.Success(Unit)
    if (databaseSnapshots && (file.name.endsWith(".sqlite-wal") || file.name.endsWith(".sqlite-shm"))) return Result.Success(Unit)
    return captureResult("Could not read a backup entry.") {
    val source = file.canonicalFile
    if (!source.toPath().startsWith(root.toPath())) return Result.Failure("Backup cannot include symbolic links outside its source folders.")
    if (databaseSnapshots && source.name in setOf("auth.json", "auth.json.bak", "auth.json.new", "auth.json.previous")) return Result.Success(Unit)
    if (databaseSnapshots && (source.name.endsWith(".sqlite-wal") || source.name.endsWith(".sqlite-shm"))) return Result.Success(Unit)
    if ('\\' in file.name) return Result.Failure("Backup encountered an unsupported file name.")
    if (!source.isDirectory && !source.isFile) return Result.Failure("Backup encountered an unreadable file.")
    if (source.isDirectory && source in ancestors) return Result.Failure("Backup cannot include symbolic link cycles.")
    zip.putNextEntry(ZipEntry(if (source.isDirectory) name.trimEnd('/') + "/" else name))
    if (source.isFile) {
        if (databaseSnapshots && source.extension == "sqlite") {
            val snapshot = File(temporaryDirectory, "database-${UUID.randomUUID()}.sqlite")
            try {
                SQLiteDatabase.openDatabase(source.absolutePath, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use {
                    it.execSQL("VACUUM INTO ?", arrayOf(snapshot.absolutePath))
                }
                snapshot.inputStream().use { it.copyTo(zip) }
            } finally {
                snapshot.delete()
            }
        } else source.inputStream().use { it.copyTo(zip) }
    }
    zip.closeEntry()
    if (source.isDirectory) {
        val children = source.listFiles() ?: return Result.Failure("Could not read a backup folder.")
        children.sortedBy { it.name }.forEach { child -> addBackupEntry(zip, child, name.trimEnd('/') + "/" + child.name, root, databaseSnapshots, temporaryDirectory, ancestors + source).handleFailure { return Result.Failure(it) } }
    }
    }
}
