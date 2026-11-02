package com.zoffl.mybot.gateway.search

import java.io.BufferedWriter
import java.io.BufferedReader
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import kotlinx.serialization.json.JsonElement
import com.zoffl.mybot.gateway.runtime.stopAgentProcess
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

fun interface SearchProcessLauncher {
    suspend fun launch(cwd: String, command: String, owner: String): Result<Process, String>
}

suspend fun executeSearch(
    input: JsonObject,
    temporary: File,
    ioDispatcher: CoroutineDispatcher,
    launcher: SearchProcessLauncher,
): Result<JsonElement, String> = coroutineScope {
    captureResult({ it.message ?: "Search process failed." }) {
        var child: Process? = null
        val directory = File(temporary, "search/${UUID.randomUUID()}")
        try {
            if (!withContext(ioDispatcher) { directory.mkdirs() }) return@coroutineScope Result.Failure("Could not prepare search.")
            val launched = withContext(NonCancellable) {
                launcher.launch("/workspace", "TMPDIR=/tmp/search/${directory.name} PYTHONPATH=/opt/search/site-packages exec /opt/search/python/bin/python3 /opt/mybot/search.py", directory.name)
            }
            val process = launched.getOrElse { return@coroutineScope Result.Failure(it) }
            child = process
            withContext(ioDispatcher) {
                BufferedWriter(process.outputStream.writer()).use { it.write("run\n"); it.write(input.toString()) }
            }
            val output = async(ioDispatcher) { captureResult({ it.message ?: "Could not read search output." }) { BufferedReader(process.inputStream.reader()).use { it.readText() } } }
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
