package com.zoffl.mybot.stateful.search

import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.mapFailure
import com.zoffl.mybot.util.appJson
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

interface WebSearch {
    val state: StateFlow<SearchState>
    suspend fun load(): Result<Unit, String>
    suspend fun loadCatalogue(): Result<Unit, String>
    suspend fun readApiKey(id: String): Result<String, String>
    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, String>
    suspend fun deleteEngine(id: String): Result<Unit, String>
    suspend fun search(args: JsonObject): Result<JsonElement, DeviceError>
}

class StoredWebSearch(private val directory: File,
    private val ioDispatcher: CoroutineDispatcher,
    private val loadDisplayNames: suspend () -> Map<String, String>,
    private val request: suspend (JsonObject) -> Result<JsonElement, String>) : WebSearch {
    private data class LoadedSearch(val settings: SearchSettings, val defaultEngine: String?)

    private val file = File(directory, "search.json")
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<SearchState>(Readiness.Loading)
    override val state = mutableState.asStateFlow()

    override suspend fun load(): Result<Unit, String> = mutex.withLock { loadWithinLock().map {} }

    private suspend fun loadWithinLock(): Result<LoadedSearch, String> = when (val current = state.value) {
        is Readiness.Ready -> Result.Success(LoadedSearch(current.state.settings, current.state.defaultEngine))
        is Readiness.Partial -> if (current.state.settings != null && current.state.error == null) Result.Success(LoadedSearch(current.state.settings, null)) else loadPreferences()
        Readiness.Loading, Readiness.NotSetUp -> loadPreferences()
    }

    override suspend fun loadCatalogue(): Result<Unit, String> = mutex.withLock {
        loadWithinLock().flatMap { catalogue(it) }.map {}
    }

    override suspend fun readApiKey(id: String): Result<String, String> = mutex.withLock {
        loadWithinLock().handleFailure { return@withLock Result.Failure(it) }
        withContext(ioDispatcher) { read().getOrElse { return@withContext Result.Failure(it) }.let { Result.Success(it.apiKeys[id].orEmpty()) } }
    }

    override suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, String> = mutex.withLock {
        val loaded = loadWithinLock().flatMap { catalogue(it) }.getOrElse { return@withLock Result.Failure(it) }
        val engine = loaded.settings.catalogue.firstOrNull { it.id == id } ?: return@withLock Result.Failure("Unknown search engine.")
        withContext(ioDispatcher) {
            val current = read().getOrElse { return@withContext Result.Failure(it) }
            val keys = current.apiKeys.toMutableMap()
            if (engine.hasApiKey && apiKey.isNotBlank()) keys[id] = apiKey.trim() else keys.remove(id)
            write(current.copy(engines = current.engines.orEmpty() + id, apiKeys = keys.toMap(),
                defaultEngine = if (useAsDefault || current.engines.isNullOrEmpty()) id else current.defaultEngine), loaded.settings)
        }
    }

    override suspend fun deleteEngine(id: String): Result<Unit, String> = mutex.withLock {
        val loaded = loadWithinLock().flatMap { catalogue(it) }.getOrElse { return@withLock Result.Failure(it) }
        withContext(ioDispatcher) {
            val current = read().getOrElse { return@withContext Result.Failure(it) }
            val remaining = current.engines.orEmpty() - id
            write(current.copy(engines = remaining, apiKeys = current.apiKeys - id,
                defaultEngine = if (current.defaultEngine == id) remaining.firstOrNull() else current.defaultEngine), loaded.settings)
        }
    }

    override suspend fun search(args: JsonObject): Result<JsonElement, DeviceError> {
        val query = (args["query"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return Result.Failure(DeviceError("invalid_arguments", "query must be a string."))
        if (query.isBlank() || query.codePointCount(0, query.length) !in 1..128) return Result.Failure(DeviceError("invalid_arguments", "Search requires a query of 1 to 128 characters."))
        val prepared = mutex.withLock {
            val loaded = loadWithinLock().getOrElse { return@withLock Result.Failure(DeviceError("search_failed", "Could not read search settings.")) }
            val configuration = withContext(ioDispatcher) { read() }.getOrElse {
                mutableState.value = Readiness.Partial(SearchSetupState(error = "Could not load search settings."))
                return@withLock Result.Failure(DeviceError("search_failed", "Could not read search settings."))
            }
            val selected = publish(configuration, loaded.settings).defaultEngine
                ?: return@withLock Result.Failure(DeviceError("search_not_configured", "Select a default search engine in Web search settings."))
            Result.Success(configuration to selected)
        }.getOrElse { return Result.Failure(it) }
        val (configuration, selected) = prepared
        return request(buildJsonObject {
            put("operation", "search")
            put("query", query)
            put("configuration", appJson.encodeToJsonElement(configuration.copy(engines = setOf(selected), apiKeys = configuration.apiKeys.filterKeys { it == selected })))
        }).mapFailure { DeviceError("search_failed", "Web search failed. Check search settings and the network.") }
    }

    private suspend fun catalogue(loaded: LoadedSearch): Result<LoadedSearch, String> {
        if (loaded.settings.catalogueLoaded) return Result.Success(loaded)
        val response = request(buildJsonObject { put("operation", "catalogue") }).getOrElse { return Result.Failure(it) }
        val catalogue = captureResult({ it.message ?: "Could not read the search catalogue." }) { appJson.decodeFromJsonElement<List<SearchEngine>>(response) }
            .getOrElse { return Result.Failure(it) }
        val updated = loaded.copy(settings = loaded.settings.copy(catalogue = catalogue, catalogueLoaded = true))
        publish(updated)
        return Result.Success(updated)
    }

    private suspend fun loadPreferences(): Result<LoadedSearch, String> = withContext(ioDispatcher) {
        mutableState.value = Readiness.Loading
        val configuration = read().getOrElse {
            mutableState.value = Readiness.Partial(SearchSetupState(error = "Could not load search settings."))
            return@withContext Result.Failure(it)
        }
        val names = captureResult({ it.message ?: "Could not read search engine names." }) { loadDisplayNames() }.getOrElse {
            mutableState.value = Readiness.Partial(SearchSetupState(error = "Could not load search settings."))
            return@withContext Result.Failure(it)
        }
        Result.Success(publish(configuration, SearchSettings(displayNames = names)))
    }

    private fun read(): Result<SearchConfiguration, String> = captureResult({ it.message ?: "Could not read search settings." }) {
        if (file.exists()) appJson.decodeFromString(file.readText()) else SearchConfiguration()
    }

    private fun write(configuration: SearchConfiguration, settings: SearchSettings): Result<Unit, String> {
        configuration.validate(settings.catalogue).getOrElse { return Result.Failure(it) }
        return captureResult("Could not save search engine settings.") {
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not save search engine settings.")
            val temporary = File(directory, "search.json.tmp")
            temporary.writeText(appJson.encodeToString(configuration))
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            publish(configuration, settings)
        }.map {}
    }

    private fun publish(configuration: SearchConfiguration, previous: SearchSettings): LoadedSearch {
        val settings = previous.copy(engines = configuration.engines.orEmpty(), configuredKeys = configuration.apiKeys.keys)
        val selected = configuration.defaultEngine?.takeIf { it in settings.engines }
        return LoadedSearch(settings, selected).also(::publish)
    }

    private fun publish(loaded: LoadedSearch) {
        val selected = loaded.defaultEngine
        mutableState.value = if (selected != null) Readiness.Ready(SearchPreferences(loaded.settings, selected))
            else Readiness.Partial(SearchSetupState(loaded.settings))
    }
}
