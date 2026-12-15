package com.zoffl.mybot.gateway.search

import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class SearchConfiguration(val engines: Set<String>? = null, val apiKeys: Map<String, String> = emptyMap(), val defaultEngine: String? = null)

class SearchSettingsStore(
    private val app: Application,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val fileLock = Mutex()

    suspend fun read(): Result<SearchConfiguration, String> = withContext(ioDispatcher) {
        fileLock.withLock {
            captureResult("Could not load search settings.") {
                val file = File(app.noBackupFilesDir, "search.json")
                if (!file.exists()) SearchConfiguration() else appJson.decodeFromString<SearchConfiguration>(file.readText())
            }
        }
    }

    suspend fun write(configuration: SearchConfiguration): Result<Unit, String> = withContext(ioDispatcher) {
        fileLock.withLock {
            captureResult("Could not save search engine settings.") {
                val directory = app.noBackupFilesDir
                if (!directory.isDirectory && !directory.mkdirs()) return@withLock Result.Failure("Could not save search engine settings.")
                val temporary = File(directory, "search.json.tmp")
                temporary.writeText(appJson.encodeToString(configuration))
                Files.move(temporary.toPath(), File(directory, "search.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                Unit
            }
        }
    }
}
