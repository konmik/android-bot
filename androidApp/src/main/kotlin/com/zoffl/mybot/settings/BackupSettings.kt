package com.zoffl.mybot.settings

import android.util.AtomicFile
import com.zoffl.mybot.serialization.appJson
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.FileNotFoundException

interface BackupConnectionStore {
    suspend fun load(): BackupConnection
    suspend fun save(value: BackupConnection)
}

class BackupSettings constructor(private val settings: AtomicFile) : BackupConnectionStore {
    constructor(directory: File) : this(AtomicFile(File(directory, "backup-connection.json")))

    override suspend fun load(): BackupConnection = withContext(Dispatchers.IO) { synchronized(lock) {
        val bytes = try {
            settings.readFully()
        } catch (_: FileNotFoundException) {
            return@synchronized BackupConnection()
        }
        val saved = appJson.decodeFromString<StoredBackupConnection>(bytes.toString(Charsets.UTF_8))
        BackupConnection(saved.host, saved.port, saved.username, saved.password, saved.folder).also { require(it.validationError() == null) }
    } }

    override suspend fun save(value: BackupConnection) = withContext(Dispatchers.IO) { synchronized(lock) {
        val connection = value.normalized()
        require(connection.validationError() == null)
        val stream = settings.startWrite()
        try {
            stream.write(appJson.encodeToString(StoredBackupConnection(connection.host, connection.port,
                connection.username, connection.password, connection.folder)).toByteArray(Charsets.UTF_8))
            settings.finishWrite(stream)
        } catch (failure: Exception) {
            settings.failWrite(stream)
            throw failure
        }
    } }

    @Serializable
    private data class StoredBackupConnection(
        val host: String, val port: String, val username: String,
        val password: String, val folder: String,
    )

    private companion object {
        val lock = Any()
    }
}
