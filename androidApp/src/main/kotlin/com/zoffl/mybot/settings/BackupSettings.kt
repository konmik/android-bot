package com.zoffl.mybot.settings

import kotlinx.coroutines.CancellationException
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.storage.writeAtomically

import android.util.AtomicFile
import com.zoffl.mybot.serialization.appJson
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.FileNotFoundException

interface BackupConnectionStore {
    suspend fun load(): Result<BackupConnection, String>
    suspend fun save(value: BackupConnection): Result<Unit, String>
}

class BackupSettings constructor(private val settings: AtomicFile, private val ioDispatcher: CoroutineDispatcher) : BackupConnectionStore {
    constructor(directory: File, ioDispatcher: CoroutineDispatcher) : this(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher)

    private val lock = Any()

    override suspend fun load(): Result<BackupConnection, String> = withContext(ioDispatcher) { synchronized(lock) {
        val bytes = try {
            settings.readFully()
        } catch (_: FileNotFoundException) {
            return@synchronized Result.Success(BackupConnection())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@synchronized Result.Failure("Could not load the backup settings.")
        }
        when (val decoded = captureResult("Could not load the backup settings.") { appJson.decodeFromString<StoredBackupConnection>(bytes.toString(Charsets.UTF_8)) }) {
            is Result.Failure -> decoded
            is Result.Success -> {
                val saved = decoded.value
                val connection = BackupConnection(saved.host, saved.port, saved.username, saved.password, saved.folder)
                connection.validationError()?.let { return@synchronized Result.Failure(it) }
                Result.Success(connection)
            }
        }
    } }

    override suspend fun save(value: BackupConnection): Result<Unit, String> = withContext(ioDispatcher) { synchronized(lock) {
        val connection = value.normalized()
        connection.validationError()?.let { return@synchronized Result.Failure(it) }
        settings.writeAtomically({ "Could not save the backup settings." }) { stream ->
            stream.write(appJson.encodeToString(StoredBackupConnection(connection.host, connection.port,
                connection.username, connection.password, connection.folder)).toByteArray(Charsets.UTF_8))
        }
    } }

    @Serializable
    private data class StoredBackupConnection(
        val host: String, val port: String, val username: String,
        val password: String, val folder: String,
    )

}
