package com.zoffl.mybot.gateway.backup

import android.app.Application
import android.util.AtomicFile
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.writeAtomically
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class BackupSftp(app: Application, private val dispatcher: CoroutineDispatcher) {
    private val cache = app.cacheDir
    private val knownHosts = AtomicFile(File(app.noBackupFilesDir, "backup-known-hosts"))
    private val uploads = Mutex()

    suspend fun upload(connection: BackupConnection, artifact: BackupArtifact): Result<Unit, String> = withContext(dispatcher) {
        connection.validationError()?.let { return@withContext Result.Failure(it) }
        val name = artifact.name
        val archive = File(cache, name)
        if (!name.matches(Regex("[A-Za-z0-9_-]+\\.zip")) || archive.parentFile != cache ||
            !Files.isRegularFile(archive.toPath(), NOFOLLOW_LINKS)) return@withContext Result.Failure("Invalid backup archive.")
        uploads.withLock {
            captureResult({ it.message ?: "Could not upload the backup." }) { transfer(connection, archive) }.getOrElse { Result.Failure(it) }
        }
    }

    private suspend fun transfer(connection: BackupConnection, archive: File): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val ssh = JSch()
        val stored = try {
            knownHosts.readFully()
        } catch (_: FileNotFoundException) {
            if (!Files.notExists(knownHosts.baseFile.toPath(), NOFOLLOW_LINKS)) return Result.Failure("Could not read the backup server keys.")
            byteArrayOf()
        }
        ssh.setKnownHosts(stored.inputStream())
        val port = connection.port.toInt()
        val endpoint = if (port == 22) connection.host else "[${connection.host}]:$port"
        val trusted = ssh.hostKeyRepository.getHostKey(endpoint, null).orEmpty()
        val session = ssh.getSession(connection.username, connection.host, port)
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) captureResult({}) { session.disconnect() }.handleFailure { }
        }
        try {
            Closeable { session.disconnect() }.use {
                session.setConfig("StrictHostKeyChecking", if (trusted.isEmpty()) "no" else "yes")
                session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
                session.setPassword(connection.password.encodeToByteArray())
                session.timeout = 30_000
                session.connect(30_000)
                val key = session.hostKey
                if (trusted.isEmpty()) {
                    knownHosts.writeAtomically({ "Could not remember the backup server key." }) { output ->
                        output.write(stored)
                        if (stored.isNotEmpty() && stored.last() != '\n'.code.toByte()) output.write('\n'.code)
                        output.write("$endpoint ${key.type} ${key.key}\n".encodeToByteArray())
                    }.getOrElse { return Result.Failure(it) }
                } else if (trusted.none { it.key == key.key && it.type == key.type }) {
                    return Result.Failure("The backup server key changed.")
                }
                val channel = session.openChannel("sftp") as ChannelSftp
                Closeable { channel.disconnect() }.use {
                    channel.connect(30_000)
                    channel.cd(connection.folder.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?"))
                    publish(channel, archive)
                }
            }
        } finally {
            cancelHook?.dispose()
        }
        return Result.Success(Unit)
    }

    private suspend fun publish(channel: ChannelSftp, archive: File) {
        val temporary = ".${archive.name}.part"
        val context = currentCoroutineContext()
        context.ensureActive()
        Files.newInputStream(archive.toPath(), NOFOLLOW_LINKS).use { input ->
            var published = false
            try {
                channel.put(temporary).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                    }
                }
                context.ensureActive()
                channel.rename(temporary, archive.name)
                published = true
            } finally {
                if (!published) captureResult("Could not remove the incomplete upload.") { channel.rm(temporary) }.handleFailure { }
            }
        }
    }
}
