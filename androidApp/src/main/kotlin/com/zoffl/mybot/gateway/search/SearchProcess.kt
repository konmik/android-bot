package com.zoffl.mybot.gateway.search

import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.LinuxProcessId
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

class SearchProcess(
    private val storage: AgentStorage,
    private val ioDispatcher: CoroutineDispatcher,
    private val launcher: LinuxProcesses,
) {
    suspend fun execute(input: JsonObject): Result<JsonElement, String> = withContext(ioDispatcher) {
        val directory = File(storage.temporary, "search/${UUID.randomUUID()}")
        val created = captureResult("Could not prepare search.") { directory.mkdirs() }.getOrElse { return@withContext Result.Failure(it) }
        if (!created) return@withContext Result.Failure("Could not prepare search.")
        var child: LinuxProcessId? = null
        val cleanup: Result<Unit, String>
        val result = try {
            launcher.prepareSearch(directory).flatMap { process ->
                child = process
                currentCoroutineContext().ensureActive()
                launcher.start(process, closeInput = false)
                    .flatMap { launcher.send(process, input.toString(), closeInput = true) }
                    .flatMap { launcher.collect(process, 65537) }
                    .flatMap { output ->
                        if (output.exitCode != 0) Result.Failure("Search process failed.")
                        else captureResult("Invalid search output.") { appJson.parseToJsonElement(output.output) }
                    }
            }
        } finally {
            cleanup = withContext(NonCancellable) {
                (child?.let { launcher.release(it) } ?: Result.Success(Unit)).flatMap {
                    captureResult("Could not remove the search directory.") { directory.deleteRecursively() }.flatMap { deleted ->
                        if (deleted) Result.Success(Unit) else Result.Failure("Could not remove the search directory.")
                    }
                }
            }
        }
        result.flatMap { value -> cleanup.map { value } }
    }
}
