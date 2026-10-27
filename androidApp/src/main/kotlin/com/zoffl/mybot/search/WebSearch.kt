package com.zoffl.mybot.search

import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class WebSearch(private val directory: File, private val request: suspend (JsonObject) -> JsonElement) {
    private val file = File(directory, "search.json")

    suspend fun load(): SearchPreferences {
        val catalogue = loadCatalogue()
        return withContext(Dispatchers.IO) { synchronized(this@WebSearch) { preferences(read(), catalogue) } }
    }

    suspend fun save(engines: Set<String>, keyChanges: Map<String, String>): SearchPreferences {
        val catalogue = loadCatalogue()
        return withContext(Dispatchers.IO) {
            synchronized(this@WebSearch) {
                val keys = read().apiKeys.toMutableMap()
                keyChanges.forEach { (id, value) -> if (value.isBlank()) keys.remove(id) else keys[id] = value.trim() }
                val configuration = SearchConfiguration(engines.toSet(), keys.toMap())
                configuration.validate(catalogue)
                check(directory.isDirectory || directory.mkdirs()) { "Could not save search settings." }
                val temporary = File(directory, "search.json.tmp")
                temporary.writeText(appJson.encodeToString(configuration))
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                preferences(configuration, catalogue)
            }
        }
    }

    suspend fun search(args: JsonObject): JsonElement {
        val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw DeviceFailure("invalid_arguments", "query must be a string.")
        if (query.isBlank() || query.codePointCount(0, query.length) !in 1..128) {
            throw DeviceFailure("invalid_arguments", "Search requires a query of 1 to 128 characters.")
        }
        return try {
            val configuration = withContext(Dispatchers.IO) { synchronized(this@WebSearch) { read() } }
            request(buildJsonObject {
                put("operation", "search")
                put("query", query)
                put("configuration", appJson.encodeToJsonElement(configuration))
            })
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { throw DeviceFailure("search_failed", "Web search failed. Check search settings and the network.") }
    }

    private suspend fun loadCatalogue() = appJson.decodeFromJsonElement<List<SearchEngine>>(request(buildJsonObject { put("operation", "catalogue") }))

    private fun read(): SearchConfiguration = if (file.exists()) appJson.decodeFromString(file.readText()) else SearchConfiguration()

    private fun preferences(configuration: SearchConfiguration, catalogue: List<SearchEngine>) = SearchPreferences(
        catalogue, configuration.engines ?: catalogue.filter { it.enabledByDefault }.mapTo(linkedSetOf()) { it.id }, configuration.apiKeys.keys,
    )
}
