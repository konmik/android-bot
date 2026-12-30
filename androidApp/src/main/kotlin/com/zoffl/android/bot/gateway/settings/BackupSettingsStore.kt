package com.zoffl.android.bot.gateway.settings

import android.app.Application
import android.util.AtomicFile
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.writeAtomically
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

@Serializable
private data class StoredBackupConnection(
    val host: String, val port: String, val username: String, val password: String, val folder: String,
)

class BackupSettingsStore(private val app: Application, private val dispatchers: AppDispatchers) {
    private val operations = Mutex()
    private val saving = AtomicBoolean(false)
    private var file: AtomicFile? = null

    suspend fun read(): Result<BackupConnection, String> = withContext(dispatchers.io) {
        operations.withLock { readLocked() }
    }

    suspend fun write(value: BackupConnection): Result<BackupConnection, String> {
        currentCoroutineContext().ensureActive()
        if (!saving.compareAndSet(false, true)) return Result.Failure(saveError())
        return try {
            writeWithinTimeout(value)
        } finally {
            saving.set(false)
        }
    }

    private suspend fun writeWithinTimeout(value: BackupConnection): Result<BackupConnection, String> {
        val written = withTimeoutOrNull(30.seconds) {
            withContext(dispatchers.io) {
                operations.withLock {
                    captureResult({ saveError() }) { writeLocked(value) }.flatMap { it }
                }
            }
        }
        if (written != null) return written
        currentCoroutineContext().ensureActive()
        return Result.Failure(saveError())
    }

    private fun settingsFile(): AtomicFile =
        file ?: AtomicFile(File(app.noBackupFilesDir, "backup-connection.json")).also { file = it }

    private fun saveError(): String = app.getString(R.string.backup_error_save)

    private fun readLocked(): Result<BackupConnection, String> {
        val bytes = readFileBytesOrNull() ?: return Result.Success(BackupConnection())
        return bytes.flatMap(::decodeConnection)
    }

    private fun readFileBytesOrNull(): Result<ByteArray, String>? = try {
        Result.Success(settingsFile().readFully())
    } catch (_: FileNotFoundException) {
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Result.Failure(app.getString(R.string.backup_error_load))
    }

    private fun decodeConnection(bytes: ByteArray): Result<BackupConnection, String> =
        captureResult({ app.getString(R.string.backup_error_load) }) {
            appJson.decodeFromString<StoredBackupConnection>(bytes.toString(Charsets.UTF_8))
        }.flatMap(::validateStoredConnection)

    private fun validateStoredConnection(saved: StoredBackupConnection): Result<BackupConnection, String> {
        val connection = BackupConnection(saved.host, saved.port, saved.username, saved.password, saved.folder)
        return connection.validationError()?.let { Result.Failure(app.getString(it)) } ?: Result.Success(connection)
    }

    private fun writeLocked(value: BackupConnection): Result<BackupConnection, String> {
        val connection = value.normalized()
        connection.validationError()?.let { return Result.Failure(app.getString(it)) }
        val payload = StoredBackupConnection(connection.host, connection.port, connection.username, connection.password, connection.folder)
        return settingsFile().writeAtomically({ saveError() }) {
            it.write(appJson.encodeToString(payload).toByteArray(Charsets.UTF_8))
        }.map { connection }
    }
}
