package com.zoffl.mybot.search

import com.zoffl.mybot.device.DeviceFailure
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.ui.AppStateService
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal class WebSearch(private val directory: File, private val service: AppStateService,
    private val loadDisplayNames: suspend () -> Map<String, String>,
    private val request: suspend (JsonObject) -> JsonElement) {
    private val file = File(directory, "search.json")
    private val mutex = Mutex()

    suspend fun load(): SearchPreferences = mutex.withLock {
        if (service.state.value.searchSettings.loaded) return@withLock service.state.value.searchSettings
        loadPreferences()
    }

    suspend fun loadCatalogue(): SearchPreferences = mutex.withLock {
        if (!service.state.value.searchSettings.loaded) loadPreferences()
        catalogue()
        service.state.value.searchSettings
    }

    suspend fun readApiKey(id: String): String = mutex.withLock {
        withContext(Dispatchers.IO) { read().apiKeys[id].orEmpty() }
    }

    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): SearchPreferences = mutex.withLock {
        if (!service.state.value.searchSettings.loaded) loadPreferences()
        val catalogue = catalogue()
        val engine = catalogue.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Unknown search engine.")
        withContext(Dispatchers.IO) {
            val current = read()
            val keys = current.apiKeys.toMutableMap()
            if (engine.hasApiKey && apiKey.isNotBlank()) keys[id] = apiKey.trim() else keys.remove(id)
            val configuration = current.copy(engines = current.engines.orEmpty() + id, apiKeys = keys.toMap(),
                defaultEngine = if (useAsDefault || current.engines.isNullOrEmpty()) id else current.defaultEngine)
            write(configuration, catalogue)
        }
    }

    suspend fun deleteEngine(id: String): SearchPreferences = mutex.withLock {
        if (!service.state.value.searchSettings.loaded) loadPreferences()
        val catalogue = catalogue()
        withContext(Dispatchers.IO) {
            val current = read()
            val remaining = current.engines.orEmpty() - id
            write(current.copy(engines = remaining, apiKeys = current.apiKeys - id,
                defaultEngine = if (current.defaultEngine == id) remaining.firstOrNull() else current.defaultEngine), catalogue)
        }
    }

    suspend fun search(args: JsonObject): JsonElement {
        val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw DeviceFailure("invalid_arguments", "query must be a string.")
        if (query.isBlank() || query.codePointCount(0, query.length) !in 1..128) {
            throw DeviceFailure("invalid_arguments", "Search requires a query of 1 to 128 characters.")
        }
        val configuration = try {
            mutex.withLock { withContext(Dispatchers.IO) { read() } }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { throw DeviceFailure("search_failed", "Could not read search settings.") }
        val selected = configuration.defaultEngine
            ?: throw DeviceFailure("search_not_configured", "Select a default search engine in Web search settings.")
        return try {
            request(buildJsonObject {
                put("operation", "search")
                put("query", query)
                put("configuration", appJson.encodeToJsonElement(configuration.copy(engines = setOf(selected),
                    apiKeys = configuration.apiKeys.filterKeys { it == selected })))
            })
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { throw DeviceFailure("search_failed", "Web search failed. Check search settings and the network.") }
    }

    private suspend fun catalogue(): List<SearchEngine> {
        val preferences = service.state.value.searchSettings
        if (preferences.catalogueLoaded) return preferences.catalogue
        val catalogue = appJson.decodeFromJsonElement<List<SearchEngine>>(request(buildJsonObject { put("operation", "catalogue") }))
        service.update { it.copy(searchSettings = it.searchSettings.copy(catalogue = catalogue, catalogueLoaded = true)) }
        return catalogue
    }

    private suspend fun loadPreferences(): SearchPreferences = withContext(Dispatchers.IO) {
        val configuration = read()
        val names = loadDisplayNames()
        publish(configuration, names)
    }

    private fun read(): SearchConfiguration = if (file.exists()) appJson.decodeFromString(file.readText()) else SearchConfiguration()

    private fun write(configuration: SearchConfiguration, catalogue: List<SearchEngine>): SearchPreferences {
        configuration.validate(catalogue)
        check(directory.isDirectory || directory.mkdirs()) { "Could not save search settings." }
        val temporary = File(directory, "search.json.tmp")
        temporary.writeText(appJson.encodeToString(configuration))
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return publish(configuration, service.state.value.searchSettings.displayNames)
    }

    private fun publish(configuration: SearchConfiguration, names: Map<String, String>): SearchPreferences {
        val preferences = service.state.value.searchSettings.copy(displayNames = names, engines = configuration.engines.orEmpty(),
            configuredKeys = configuration.apiKeys.keys, defaultEngine = configuration.defaultEngine, loaded = true)
        service.update { it.copy(searchSettings = preferences) }
        return preferences
    }
}
