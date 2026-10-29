package com.zoffl.mybot.search

import com.zoffl.mybot.runtime.AgentProcessLauncher
import com.zoffl.mybot.runtime.AgentStorage
import com.zoffl.mybot.runtime.stopAgentProcess
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.OutputStream

class SearxngRuntime(private val launcher: AgentProcessLauncher, private val storage: AgentStorage) {
    suspend fun execute(input: JsonObject) = coroutineScope {
        var child: Process? = null
        val directory = File(storage.temporary, "search/${UUID.randomUUID()}")
        try {
            withContext(Dispatchers.IO) { check(directory.mkdirs()) { "Could not prepare search." } }
            withContext(NonCancellable) {
                child = launcher.openShell("/workspace", "TMPDIR=/tmp/search/${directory.name} PYTHONPATH=/opt/search/site-packages exec /opt/search/python/bin/python3 /opt/mybot/search.py", directory.name)
            }
            val process = requireNotNull(child)
            withContext(Dispatchers.IO) {
                process.outputStream.bufferedWriter().use { it.write("run\n"); it.write(input.toString()) }
            }
            val output = async(Dispatchers.IO) { process.inputStream.bufferedReader().use { it.readText() } }
            val errors = async(Dispatchers.IO) { process.errorStream.use { it.copyTo(OutputStream.nullOutputStream()) } }
            check(runInterruptible(Dispatchers.IO) { process.waitFor() } == 0) { "Search process failed." }
            errors.await()
            appJson.parseToJsonElement(output.await())
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                child?.let(::stopAgentProcess)
                directory.deleteRecursively()
            }
        }
    }
}
