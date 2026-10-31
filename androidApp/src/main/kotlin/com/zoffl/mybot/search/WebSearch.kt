package com.zoffl.mybot.search

import com.zoffl.mybot.device.DeviceError
import com.zoffl.mybot.result.map
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import com.zoffl.mybot.result.mapFailure
import com.zoffl.mybot.serialization.appJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

class WebSearch(private val directory: File,
    private val ioDispatcher: CoroutineDispatcher,
    private val loadDisplayNames: suspend () -> Map<String, String>,
    private val request: suspend (JsonObject) -> Result<JsonElement, String>) {
    private val file = File(directory, "search.json")
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(SearchPreferences())
    val state = mutableState.asStateFlow()

    suspend fun load(): Result<SearchPreferences, String> = mutex.withLock {
        if (state.value.loaded) Result.Success(state.value) else loadPreferences()
    }

    suspend fun loadCatalogue(): Result<SearchPreferences, String> = mutex.withLock {
        if (!state.value.loaded) loadPreferences().map { Unit }.getOrElse { return@withLock Result.Failure(it) }
        catalogue().map { state.value }
    }

    suspend fun readApiKey(id: String): Result<String, String> = mutex.withLock {
        withContext(ioDispatcher) { read().getOrElse { return@withContext Result.Failure(it) }.let { Result.Success(it.apiKeys[id].orEmpty()) } }
    }

    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<SearchPreferences, String> = mutex.withLock {
        if (!state.value.loaded) loadPreferences().map { Unit }.getOrElse { return@withLock Result.Failure(it) }
        val catalogue = catalogue().getOrElse { return@withLock Result.Failure(it) }
        val engine = catalogue.firstOrNull { it.id == id } ?: return@withLock Result.Failure("Unknown search engine.")
        withContext(ioDispatcher) {
            val current = read().getOrElse { return@withContext Result.Failure(it) }
            val keys = current.apiKeys.toMutableMap()
            if (engine.hasApiKey && apiKey.isNotBlank()) keys[id] = apiKey.trim() else keys.remove(id)
            write(current.copy(engines = current.engines.orEmpty() + id, apiKeys = keys.toMap(),
                defaultEngine = if (useAsDefault || current.engines.isNullOrEmpty()) id else current.defaultEngine), catalogue)
        }
    }

    suspend fun deleteEngine(id: String): Result<SearchPreferences, String> = mutex.withLock {
        if (!state.value.loaded) loadPreferences().map { Unit }.getOrElse { return@withLock Result.Failure(it) }
        val catalogue = catalogue().getOrElse { return@withLock Result.Failure(it) }
        withContext(ioDispatcher) {
            val current = read().getOrElse { return@withContext Result.Failure(it) }
            val remaining = current.engines.orEmpty() - id
            write(current.copy(engines = remaining, apiKeys = current.apiKeys - id,
                defaultEngine = if (current.defaultEngine == id) remaining.firstOrNull() else current.defaultEngine), catalogue)
        }
    }

    suspend fun search(args: JsonObject): Result<JsonElement, DeviceError> {
        val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return Result.Failure(DeviceError("invalid_arguments", "query must be a string."))
        if (query.isBlank() || query.codePointCount(0, query.length) !in 1..128) return Result.Failure(DeviceError("invalid_arguments", "Search requires a query of 1 to 128 characters."))
        val configuration = mutex.withLock { withContext(ioDispatcher) { read() } }
            .getOrElse { return Result.Failure(DeviceError("search_failed", "Could not read search settings.")) }
        val selected = configuration.defaultEngine ?: return Result.Failure(DeviceError("search_not_configured", "Select a default search engine in Web search settings."))
        return request(buildJsonObject {
            put("operation", "search")
            put("query", query)
            put("configuration", appJson.encodeToJsonElement(configuration.copy(engines = setOf(selected), apiKeys = configuration.apiKeys.filterKeys { it == selected })))
        }).mapFailure { DeviceError("search_failed", "Web search failed. Check search settings and the network.") }
    }

    private suspend fun catalogue(): Result<List<SearchEngine>, String> {
        val preferences = state.value
        if (preferences.catalogueLoaded) return Result.Success(preferences.catalogue)
        val response = request(buildJsonObject { put("operation", "catalogue") }).getOrElse { return Result.Failure(it) }
        val catalogue = captureResult({ it.message ?: "Could not read the search catalogue." }) { appJson.decodeFromJsonElement<List<SearchEngine>>(response) }
            .getOrElse { return Result.Failure(it) }
        mutableState.update { it.copy(catalogue = catalogue, catalogueLoaded = true) }
        return Result.Success(catalogue)
    }

    private suspend fun loadPreferences(): Result<SearchPreferences, String> = withContext(ioDispatcher) {
        mutableState.update { it.copy(error = null) }
        val configuration = read().getOrElse {
            mutableState.update { current -> current.copy(error = "Could not load search settings.") }
            return@withContext Result.Failure(it)
        }
        val names = captureResult({ it.message ?: "Could not read search engine names." }) { loadDisplayNames() }.getOrElse {
            mutableState.update { current -> current.copy(error = "Could not load search settings.") }
            return@withContext Result.Failure(it)
        }
        Result.Success(publish(configuration, names))
    }

    private fun read(): Result<SearchConfiguration, String> = captureResult({ it.message ?: "Could not read search settings." }) {
        if (file.exists()) appJson.decodeFromString(file.readText()) else SearchConfiguration()
    }

    private fun write(configuration: SearchConfiguration, catalogue: List<SearchEngine>): Result<SearchPreferences, String> {
        configuration.validate(catalogue).getOrElse { return Result.Failure(it) }
        return captureResult("Could not save search engine settings.") {
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not save search engine settings.")
            val temporary = File(directory, "search.json.tmp")
            temporary.writeText(appJson.encodeToString(configuration))
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            publish(configuration, state.value.displayNames)
        }
    }

    private fun publish(configuration: SearchConfiguration, names: Map<String, String>): SearchPreferences {
        val preferences = state.value.copy(displayNames = names, engines = configuration.engines.orEmpty(),
            configuredKeys = configuration.apiKeys.keys, defaultEngine = configuration.defaultEngine, loaded = true, error = null)
        mutableState.value = preferences
        return preferences
    }
}
