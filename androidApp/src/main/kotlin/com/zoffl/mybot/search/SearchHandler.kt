package com.zoffl.mybot.search

import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.runtime.AgentProcessLauncher
import com.zoffl.mybot.runtime.AgentStorage
import com.zoffl.mybot.runtime.stopAgentProcess
import com.zoffl.mybot.serialization.appJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import java.io.File
import java.util.UUID

@Serializable
private data class SearchInput(val query: String, val engines: Set<String>, val apiKeys: Map<String, String>)

internal class SearchHandler(private val settings: SearchSettings, private val launcher: AgentProcessLauncher, private val storage: AgentStorage) {
    suspend fun search(args: JsonObject) = coroutineScope {
        val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw DeviceFailure("invalid_arguments", "query must be a string.")
        try { validateSearchQuery(query) }
        catch (error: IllegalArgumentException) { throw DeviceFailure("invalid_arguments", requireNotNull(error.message)) }
        var child: Process? = null
        val directory = File(storage.temporary, "search/${UUID.randomUUID()}")
        try {
            val configuration = settings.readConfiguration()
            withContext(Dispatchers.IO) { check(directory.mkdirs()) { "Could not prepare search." } }
            withContext(NonCancellable) {
                child = launcher.openShell("/workspace", "TMPDIR=/tmp/search/${directory.name} PYTHONPATH=/opt/search/site-packages exec /opt/search/python/bin/python3 /opt/mybot/search.py", directory.name)
            }
            val process = requireNotNull(child)
            withContext(Dispatchers.IO) {
                process.outputStream.bufferedWriter().use {
                    it.write("run\n")
                    it.write(appJson.encodeToString(SearchInput(query, configuration.engines, configuration.apiKeys)))
                }
            }
            val output = async(Dispatchers.IO) {
                process.inputStream.bufferedReader().use { reader ->
                    val text = StringBuilder()
                    val buffer = CharArray(4096)
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        check(text.length + count <= 65536) { "Search output is too large." }
                        text.appendRange(buffer, 0, count)
                    }
                    text.toString()
                }
            }
            val errors = async(Dispatchers.IO) { process.errorStream.use { it.copyTo(java.io.OutputStream.nullOutputStream()) } }
            val status = runInterruptible(Dispatchers.IO) { process.waitFor() }
            check(status == 0) { "Search process failed." }
            val results = appJson.decodeFromString<List<SearchResult>>(output.await())
            errors.await()
            check(results.size <= 5 && results.all { it.summary.codePointCount(0, it.summary.length) <= 800 && (it.url.startsWith("https://") || it.url.startsWith("http://")) }) { "Invalid search results." }
            appJson.encodeToJsonElement(results)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw DeviceFailure("search_failed", "Web search failed. Check search settings and the network.")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                child?.let(::stopAgentProcess)
                directory.deleteRecursively()
            }
        }
    }
}
