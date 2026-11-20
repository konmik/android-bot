package com.zoffl.mybot.gateway.settings

import android.app.Application

import kotlinx.coroutines.CancellationException
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.writeAtomically

import android.util.AtomicFile
import com.zoffl.mybot.util.appJson
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.FileNotFoundException

data class BackupSettingsState(val connection: BackupConnection? = null, val error: String? = null)

class BackupSettings(private val settings: AtomicFile, ioDispatcher: CoroutineDispatcher) {
    constructor(app: Application, ioDispatcher: CoroutineDispatcher) : this(AtomicFile(File(app.noBackupFilesDir, "backup-connection.json")), ioDispatcher)

    private val operations = ioDispatcher.limitedParallelism(1)
    private val mutableState = MutableStateFlow(BackupSettingsState())
    val state = mutableState.asStateFlow()

    suspend fun load(): Result<BackupConnection, String> = withContext(operations) {
        val result = read()
        mutableState.value = when (result) {
            is Result.Success -> BackupSettingsState(result.value)
            is Result.Failure -> mutableState.value.copy(error = result.error)
        }
        result
    }

    private fun read(): Result<BackupConnection, String> {
        val bytes = try {
            settings.readFully()
        } catch (_: FileNotFoundException) {
            return Result.Success(BackupConnection())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return Result.Failure("Could not load the backup settings.")
        }
        return when (val decoded = captureResult("Could not load the backup settings.") { appJson.decodeFromString<StoredBackupConnection>(bytes.toString(Charsets.UTF_8)) }) {
            is Result.Failure -> decoded
            is Result.Success -> {
                val saved = decoded.value
                val connection = BackupConnection(saved.host, saved.port, saved.username, saved.password, saved.folder)
                connection.validationError()?.let { return Result.Failure(it) }
                Result.Success(connection)
            }
        }
    }

    suspend fun save(value: BackupConnection): Result<Unit, String> = withContext(operations) {
        val connection = value.normalized()
        connection.validationError()?.let { return@withContext Result.Failure(it) }
        val result = settings.writeAtomically({ "Could not save the backup settings." }) { stream ->
            stream.write(appJson.encodeToString(StoredBackupConnection(connection.host, connection.port,
                connection.username, connection.password, connection.folder)).toByteArray(Charsets.UTF_8))
        }
        if (result is Result.Success) mutableState.value = BackupSettingsState(connection)
        result
    }

    @Serializable
    private data class StoredBackupConnection(
        val host: String, val port: String, val username: String,
        val password: String, val folder: String,
    )

}
