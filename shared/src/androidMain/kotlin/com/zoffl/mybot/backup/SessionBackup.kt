package com.zoffl.mybot.backup

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.UserInfo
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.runtime.RuntimeStorage
import com.zoffl.mybot.runtime.EmbeddedLinuxSettings
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.BackupProtocol
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply

class SessionBackup(private val application: Application) {
    suspend fun upload(connection: BackupConnection, projects: ProjectsState, defaultSessionId: String? = null): String = withContext(Dispatchers.IO) {
        val target = connection.normalized()
        require(target.validationError() == null) { target.validationError().orEmpty() }
        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.now())
        val archive = File(application.cacheDir, "backup-$timestamp-${UUID.randomUUID()}.zip")
        try {
            createBackupArchive(application.filesDir, archive, projects, defaultSessionId,
                embeddedLinux = EmbeddedLinuxSettings.load(application) != null)
            when (target.protocol) {
                BackupProtocol.FTP -> uploadFtp(target, archive)
                BackupProtocol.SFTP -> synchronized(hostKeyLock) { uploadSftp(target, archive) }
            }
            archive.name
        } finally {
            archive.delete()
        }
    }

    private fun uploadFtp(connection: BackupConnection, archive: File) {
        val client = FTPClient().apply {
            connectTimeout = timeoutMillis
            defaultTimeout = timeoutMillis
            setDataTimeout(java.time.Duration.ofMillis(timeoutMillis.toLong()))
        }
        val temporaryName = "${archive.name}.part"
        var uploading = false
        try {
            client.connect(connection.host, connection.port.toInt())
            check(FTPReply.isPositiveCompletion(client.replyCode)) { "The FTP server refused the connection." }
            client.soTimeout = timeoutMillis
            check(client.login(connection.username, connection.password)) { "FTP login failed." }
            client.enterLocalPassiveMode()
            check(client.setFileType(FTP.BINARY_FILE_TYPE)) { "Could not select binary FTP transfer." }
            check(client.changeWorkingDirectory(connection.folder)) { "The backup folder is not accessible." }
            uploading = true
            archive.inputStream().use { check(client.storeFile(temporaryName, it)) { "The FTP upload failed." } }
            check(client.rename(temporaryName, archive.name)) { "Could not finish the FTP backup." }
            uploading = false
        } finally {
            if (uploading && client.isConnected) runCatching { client.deleteFile(temporaryName) }
            if (client.isConnected) runCatching { client.disconnect() }
        }
    }

    private fun uploadSftp(connection: BackupConnection, archive: File) {
        val knownHosts = File(application.noBackupFilesDir, "backup-known-hosts")
        knownHosts.createNewFile()
        val jsch = JSch().apply { setKnownHosts(knownHosts.absolutePath) }
        val host = if (connection.port.toInt() == 22) connection.host else "[${connection.host}]:${connection.port.toInt()}"
        val session = jsch.getSession(connection.username, connection.host, connection.port.toInt()).apply {
            setPassword(connection.password)
            setConfig("StrictHostKeyChecking", "ask")
            setConfig("PreferredAuthentications", "password,keyboard-interactive")
            timeout = timeoutMillis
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
            session.connect(timeoutMillis)
            val connected = (session.openChannel("sftp") as ChannelSftp).apply { connect(timeoutMillis) }
            channel = connected
            connected.cd(connection.folder)
            uploading = true
            archive.inputStream().use { connected.put(it, temporaryName) }
            connected.rename(temporaryName, archive.name)
            uploading = false
        } finally {
            if (uploading) runCatching { channel?.rm(temporaryName) }
            channel?.disconnect()
            session.disconnect()
        }
    }

    private companion object {
        const val timeoutMillis = 30_000
        val hostKeyLock = Any()
    }
}

internal fun createBackupArchive(filesDirectory: File, output: File, projects: ProjectsState, defaultSessionId: String? = null, embeddedLinux: Boolean = false) {
    val storage = RuntimeStorage(filesDirectory)
    val temporaryDirectory = checkNotNull(output.absoluteFile.parentFile)
    val metadata = BackupMetadata(version = if (embeddedLinux) 2 else 1, runtime = if (embeddedLinux) "embedded-linux" else "bundled",
        selectedId = projects.selectedId, defaultSessionId = defaultSessionId,
        projects = projects.projects)
    val roots = if (embeddedLinux) {
        val linux = File(filesDirectory, "linux/rootfs")
        listOf("sessions" to File(linux, "sessions"), "projects" to File(linux, "projects"), "workspace" to File(linux, "workspace"))
    } else listOf("sessions" to storage.sessionsDirectory, "projects" to File(filesDirectory, "projects"), "workspace" to storage.workspaceDirectory)
    ZipOutputStream(output.outputStream().buffered()).use { zip ->
        zip.putNextEntry(ZipEntry("projects.json"))
        zip.write(appJson.encodeToString(metadata).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        for ((name, root) in roots) {
            if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(checkNotNull(root.parentFile).toPath())) error("Backup cannot include symbolic links.")
            check(root.canonicalFile.toPath().startsWith(filesDirectory.canonicalFile.toPath())) { "Backup source is outside app storage." }
            if (root.exists()) addBackupEntry(zip, root, "$name/", root.canonicalFile,
                databaseSnapshots = embeddedLinux && name == "sessions", temporaryDirectory = temporaryDirectory)
        }
    }
}

@Serializable
private data class BackupMetadata(
    val version: Int = 1,
    val runtime: String = "bundled",
    val selectedId: String?,
    val defaultSessionId: String?,
    val projects: List<Project>,
)

private fun addBackupEntry(zip: ZipOutputStream, file: File, name: String, root: File, databaseSnapshots: Boolean = false, temporaryDirectory: File) {
    if (databaseSnapshots && file.name in setOf("auth.json", "auth.json.bak", "auth.json.new")) return
    if (databaseSnapshots && (file.name.endsWith(".sqlite-wal") || file.name.endsWith(".sqlite-shm"))) return
    check(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile.toPath().startsWith(root.toPath())) { "Backup cannot include symbolic links outside its source folders." }
    check('\\' !in file.name) { "Backup encountered an unsupported file name." }
    check(file.isDirectory || file.isFile) { "Backup encountered an unreadable file." }
    zip.putNextEntry(ZipEntry(if (file.isDirectory) name.trimEnd('/') + "/" else name))
    if (file.isFile) {
        if (databaseSnapshots && file.extension == "sqlite") {
            val snapshot = File(temporaryDirectory, "database-${UUID.randomUUID()}.sqlite")
            try {
                SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use {
                    it.execSQL("VACUUM INTO ?", arrayOf(snapshot.absolutePath))
                }
                snapshot.inputStream().use { it.copyTo(zip) }
            } finally {
                snapshot.delete()
            }
        } else file.inputStream().use { it.copyTo(zip) }
    }
    zip.closeEntry()
    if (file.isDirectory) {
        val children = checkNotNull(file.listFiles()) { "Could not read a backup folder." }
        children.sortedBy { it.name }.forEach { addBackupEntry(zip, it, name.trimEnd('/') + "/" + it.name, root, databaseSnapshots, temporaryDirectory) }
    }
}
