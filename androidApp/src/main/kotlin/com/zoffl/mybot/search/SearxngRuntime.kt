package com.zoffl.mybot.search

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import kotlinx.serialization.json.JsonElement
import com.zoffl.mybot.runtime.AgentProcessLauncher
import com.zoffl.mybot.runtime.AgentStorage
import com.zoffl.mybot.runtime.stopAgentProcess
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.OutputStream

class SearxngRuntime(private val launcher: AgentProcessLauncher, private val storage: AgentStorage, private val ioDispatcher: CoroutineDispatcher) {
    suspend fun execute(input: JsonObject): Result<JsonElement, String> = coroutineScope {
        captureResult({ it.message ?: "Search process failed." }) {
        var child: Process? = null
        val directory = File(storage.temporary, "search/${UUID.randomUUID()}")
        try {
            if (!withContext(ioDispatcher) { directory.mkdirs() }) return@coroutineScope Result.Failure("Could not prepare search.")
            val launched = withContext(NonCancellable) {
                launcher.openShell("/workspace", "TMPDIR=/tmp/search/${directory.name} PYTHONPATH=/opt/search/site-packages exec /opt/search/python/bin/python3 /opt/mybot/search.py", directory.name)
            }
            val process = launched.getOrElse { return@coroutineScope Result.Failure(it) }
            child = process
            withContext(ioDispatcher) {
                process.outputStream.bufferedWriter().use { it.write("run\n"); it.write(input.toString()) }
            }
            val output = async(ioDispatcher) { captureResult({ it.message ?: "Could not read search output." }) { process.inputStream.bufferedReader().use { it.readText() } } }
            val errors = async(ioDispatcher) { captureResult({ it.message ?: "Could not read search errors." }) { process.errorStream.use { it.copyTo(OutputStream.nullOutputStream()); Unit } } }
            if (runInterruptible(ioDispatcher) { process.waitFor() } != 0) return@coroutineScope Result.Failure("Search process failed.")
            errors.await().getOrElse { return@coroutineScope Result.Failure(it) }
            appJson.parseToJsonElement(output.await().getOrElse { return@coroutineScope Result.Failure(it) })
        } finally {
            withContext(NonCancellable + ioDispatcher) {
                child?.let(::stopAgentProcess)
                directory.deleteRecursively()
            }
        }
        }
    }
}
