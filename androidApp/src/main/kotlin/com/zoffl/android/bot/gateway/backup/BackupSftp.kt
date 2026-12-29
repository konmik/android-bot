package com.zoffl.android.bot.gateway.backup

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import android.util.AtomicFile
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.validationError
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.writeAtomically
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class BackupSftp(private val app: Application, private val dispatchers: AppDispatchers) {
    private val cache = app.cacheDir
    private val knownHosts = AtomicFile(File(app.noBackupFilesDir, "backup-known-hosts"))
    private val uploads = Mutex()

    suspend fun upload(connection: BackupConnection, artifact: BackupArtifact): Result<Unit, String> = withContext(dispatchers.io) {
        uploadOnIo(connection, artifact)
    }

    private suspend fun uploadOnIo(connection: BackupConnection, artifact: BackupArtifact): Result<Unit, String> {
        val archive = validateUpload(connection, artifact)
        if (archive is Result.Failure) return archive
        return uploads.withLock {
            transferSafely(connection, (archive as Result.Success).value)
        }
    }

    private fun validateUpload(connection: BackupConnection, artifact: BackupArtifact): Result<File, String> {
        connection.validationError()?.let { return Result.Failure(app.getString(it)) }
        val name = artifact.name
        val archive = File(cache, name)
        if (!isValidArchiveFile(name, archive)) return Result.Failure("Invalid backup archive.")
        return Result.Success(archive)
    }

    private fun isValidArchiveFile(name: String, archive: File): Boolean =
        name.matches(ARCHIVE_NAME) && archive.parentFile == cache && Files.isRegularFile(archive.toPath(), NOFOLLOW_LINKS)

    private suspend fun transferSafely(connection: BackupConnection, archive: File): Result<Unit, String> = try {
        transfer(connection, archive)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        Result.Failure(uploadError(error))
    }

    private fun uploadError(error: Exception): String = error.message ?: "Could not upload the backup."

    private suspend fun transfer(connection: BackupConnection, archive: File): Result<Unit, String> {
        val context = currentCoroutineContext()
        context.ensureActive()
        val storedResult = readKnownHosts()
        if (storedResult is Result.Failure) return storedResult
        val stored = (storedResult as Result.Success).value
        val ssh = JSch()
        ssh.setKnownHosts(stored.inputStream())
        val port = connection.port.toInt()
        val endpoint = formatEndpoint(connection.host, port)
        val trusted = ssh.hostKeyRepository.getHostKey(endpoint, null).orEmpty()
        val session = ssh.getSession(connection.username, connection.host, port)
        val cancelHook = registerCancelHook(context, session)
        return try {
            runInterruptible(dispatchers.io) {
                transferWithSession(session, connection, endpoint, stored, trusted, archive, context)
            }
        } finally {
            cancelHook?.dispose()
            withContext(NonCancellable + dispatchers.io) {
                captureResult({}) { session.disconnect() }.handleFailure { }
            }
        }
    }

    private fun readKnownHosts(): Result<ByteArray, String> = try {
        Result.Success(knownHosts.readFully())
    } catch (_: FileNotFoundException) {
        if (!Files.notExists(knownHosts.baseFile.toPath(), NOFOLLOW_LINKS)) {
            Result.Failure("Could not read the backup server keys.")
        } else {
            Result.Success(byteArrayOf())
        }
    }

    private fun formatEndpoint(host: String, port: Int): String = if (port == 22) host else "[$host]:$port"

    private fun registerCancelHook(context: CoroutineContext, session: Session): DisposableHandle? =
        context[Job]?.invokeOnCompletion { cause -> disconnectIfCancelled(cause, session) }

    private fun disconnectIfCancelled(cause: Throwable?, session: Session) {
        if (cause is CancellationException) captureResult({}) { session.disconnect() }.handleFailure { }
    }

    private fun transferWithSession(
        session: Session,
        connection: BackupConnection,
        endpoint: String,
        stored: ByteArray,
        trusted: Array<out HostKey>,
        archive: File,
        context: CoroutineContext,
    ): Result<Unit, String> {
        connectSession(session, connection, trusted.isEmpty())
        val verified = verifyHostKey(endpoint, stored, trusted, session.hostKey)
        if (verified is Result.Failure) return verified
        uploadOverSftp(session, connection.folder, archive, context)
        return Result.Success(Unit)
    }

    private fun connectSession(session: Session, connection: BackupConnection, trustOnFirstUse: Boolean) {
        session.setConfig("StrictHostKeyChecking", if (trustOnFirstUse) "no" else "yes")
        session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        session.setPassword(connection.password.encodeToByteArray())
        session.timeout = 30_000
        session.connect(30_000)
    }

    private fun verifyHostKey(
        endpoint: String,
        stored: ByteArray,
        trusted: Array<out HostKey>,
        key: HostKey,
    ): Result<Unit, String> {
        if (trusted.isEmpty()) return appendKnownHost(stored, endpoint, key)
        if (!hasMatchingHostKey(trusted, key)) return Result.Failure("The backup server key changed.")
        return Result.Success(Unit)
    }

    private fun appendKnownHost(stored: ByteArray, endpoint: String, key: HostKey): Result<Unit, String> =
        knownHosts.writeAtomically({ "Could not remember the backup server key." }) { output ->
            output.write(stored)
            if (needsTrailingNewline(stored)) output.write('\n'.code)
            output.write("$endpoint ${key.type} ${key.key}\n".encodeToByteArray())
        }

    private fun needsTrailingNewline(stored: ByteArray): Boolean = when {
        stored.isEmpty() -> false
        else -> isNonNewlineByte(stored[stored.size - 1])
    }

    private fun isNonNewlineByte(value: Byte): Boolean = value != '\n'.code.toByte()

    private fun hasMatchingHostKey(trusted: Array<out HostKey>, key: HostKey): Boolean {
        for (entry in trusted) {
            if (entry.key == key.key && entry.type == key.type) return true
        }
        return false
    }

    private fun uploadOverSftp(session: Session, folder: String, archive: File, context: CoroutineContext) {
        val channel = session.openChannel("sftp") as ChannelSftp
        try {
            channel.connect(30_000)
            channel.cd(folder.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?"))
            publish(channel, archive, context)
        } finally {
            runUninterrupted { channel.disconnect() }
        }
    }

    private fun publish(channel: ChannelSftp, archive: File, context: CoroutineContext) {
        val temporary = ".${archive.name}.part"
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
                runUninterrupted { cleanupIncompleteUpload(published, channel, temporary) }
            }
        }
    }

    private fun cleanupIncompleteUpload(published: Boolean, channel: ChannelSftp, temporary: String) {
        if (!published) captureResult("Could not remove the incomplete upload.") { channel.rm(temporary) }.handleFailure { }
    }

    private companion object {
        val ARCHIVE_NAME = Regex("[A-Za-z0-9_-]+\\.zip")
    }
}
