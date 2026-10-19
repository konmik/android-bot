package com.zoffl.mybot.settings

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class BackupSettings(directory: File) {
    private val settings = AtomicFile(File(directory, "backup-connection.json"))

    suspend fun load(): BackupConnection = withContext(Dispatchers.IO) { synchronized(lock) {
        val bytes = try {
            settings.readFully()
        } catch (_: java.io.FileNotFoundException) {
            return@synchronized BackupConnection()
        }
        val json = JSONObject(bytes.toString(Charsets.UTF_8))
        BackupConnection(
            host = json.getString("host"),
            port = json.getString("port"),
            username = json.getString("username"),
            password = json.getString("password"),
            folder = json.getString("folder"),
            protocol = BackupProtocol.valueOf(json.getString("protocol")),
        ).also { require(it.validationError() == null) }
    } }

    suspend fun save(value: BackupConnection) = withContext(Dispatchers.IO) { synchronized(lock) {
        val connection = value.normalized()
        require(connection.validationError() == null)
        val json = JSONObject()
            .put("host", connection.host)
            .put("port", connection.port)
            .put("username", connection.username)
            .put("password", connection.password)
            .put("folder", connection.folder)
            .put("protocol", connection.protocol.name)
        val stream = settings.startWrite()
        try {
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            settings.finishWrite(stream)
        } catch (failure: Exception) {
            settings.failWrite(stream)
            throw failure
        }
    } }

    private companion object {
        val lock = Any()
    }
}
