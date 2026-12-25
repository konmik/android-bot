package com.zoffl.android.bot.gateway.settings

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import android.util.AtomicFile
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.writeAtomically
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
private data class StoredBackupConnection(
    val host: String, val port: String, val username: String, val password: String, val folder: String,
)

class BackupSettingsStore(private val app: Application, private val dispatchers: AppDispatchers) {
    private val file = AtomicFile(File(app.noBackupFilesDir, "backup-connection.json"))
    private val operations = Mutex()

    suspend fun read(): Result<BackupConnection, String> = withContext(dispatchers.io) {
        operations.withLock {
            val bytes = try {
                file.readFully()
            } catch (_: FileNotFoundException) {
                return@withLock Result.Success(BackupConnection())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withLock Result.Failure(app.getString(R.string.backup_error_load))
            }
            captureResult({ app.getString(R.string.backup_error_load) }) {
                appJson.decodeFromString<StoredBackupConnection>(bytes.toString(Charsets.UTF_8))
            }.flatMap { saved ->
                val connection = BackupConnection(saved.host, saved.port, saved.username, saved.password, saved.folder)
                connection.validationError()?.let { Result.Failure(app.getString(it)) } ?: Result.Success(connection)
            }
        }
    }

    suspend fun write(value: BackupConnection): Result<BackupConnection, String> = withContext(dispatchers.io) {
        operations.withLock {
            val connection = value.normalized()
            connection.validationError()?.let { return@withLock Result.Failure(app.getString(it)) }
            val payload = StoredBackupConnection(connection.host, connection.port, connection.username, connection.password, connection.folder)
            file.writeAtomically({ app.getString(R.string.backup_error_save) }) {
                it.write(appJson.encodeToString(payload).toByteArray(Charsets.UTF_8))
            }.map { connection }
        }
    }
}
