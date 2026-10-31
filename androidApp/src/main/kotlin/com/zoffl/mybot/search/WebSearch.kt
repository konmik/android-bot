package com.zoffl.mybot.search

import com.zoffl.mybot.device.DeviceError
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.map
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.readiness.Readiness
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
    private val mutableState = MutableStateFlow<SearchState>(Readiness.Loading)
    val state = mutableState.asStateFlow()

    suspend fun load(): Result<Unit, String> = mutex.withLock { loadWithinLock() }

    private suspend fun loadWithinLock(): Result<Unit, String> = when (val current = state.value) {
        is Readiness.Ready -> Result.Success(Unit)
        is Readiness.Partial -> if (current.state.settings != null && current.state.error == null) Result.Success(Unit) else loadPreferences()
        Readiness.Loading, Readiness.NotSetUp -> loadPreferences()
    }

    suspend fun loadCatalogue(): Result<Unit, String> = mutex.withLock {
        loadWithinLock().handleFailure { return@withLock Result.Failure(it) }
        catalogue().map { Unit }
    }

    suspend fun readApiKey(id: String): Result<String, String> = mutex.withLock {
        loadWithinLock().handleFailure { return@withLock Result.Failure(it) }
        withContext(ioDispatcher) { read().getOrElse { return@withContext Result.Failure(it) }.let { Result.Success(it.apiKeys[id].orEmpty()) } }
    }

    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, String> = mutex.withLock {
        loadWithinLock().handleFailure { return@withLock Result.Failure(it) }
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

    suspend fun deleteEngine(id: String): Result<Unit, String> = mutex.withLock {
        loadWithinLock().handleFailure { return@withLock Result.Failure(it) }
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
        val prepared = mutex.withLock {
            loadWithinLock().handleFailure { return@withLock Result.Failure(DeviceError("search_failed", "Could not read search settings.")) }
            val configuration = withContext(ioDispatcher) { read() }.getOrElse {
                mutableState.value = Readiness.Partial(SearchSetupState(error = "Could not load search settings."))
                return@withLock Result.Failure(DeviceError("search_failed", "Could not read search settings."))
            }
            val names = when (val current = state.value) {
                is Readiness.Ready -> current.state.settings.displayNames
                is Readiness.Partial -> current.state.settings?.displayNames.orEmpty()
                Readiness.Loading, Readiness.NotSetUp -> return@withLock Result.Failure(DeviceError("search_not_configured", "Select a default search engine in Web search settings."))
            }
            publish(configuration, names)
            when (val current = state.value) {
                is Readiness.Ready -> Result.Success(configuration to current.state.defaultEngine)
                is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp -> Result.Failure(DeviceError("search_not_configured", "Select a default search engine in Web search settings."))
            }
        }.getOrElse { return Result.Failure(it) }
        val (configuration, selected) = prepared
        return request(buildJsonObject {
            put("operation", "search")
            put("query", query)
            put("configuration", appJson.encodeToJsonElement(configuration.copy(engines = setOf(selected), apiKeys = configuration.apiKeys.filterKeys { it == selected })))
        }).mapFailure { DeviceError("search_failed", "Web search failed. Check search settings and the network.") }
    }

    private suspend fun catalogue(): Result<List<SearchEngine>, String> {
        val settings = when (val current = state.value) {
            is Readiness.Ready -> current.state.settings
            is Readiness.Partial -> current.state.settings ?: return Result.Failure("Could not load search settings.")
            Readiness.Loading, Readiness.NotSetUp -> return Result.Failure("Could not load search settings.")
        }
        if (settings.catalogueLoaded) return Result.Success(settings.catalogue)
        val response = request(buildJsonObject { put("operation", "catalogue") }).getOrElse { return Result.Failure(it) }
        val catalogue = captureResult({ it.message ?: "Could not read the search catalogue." }) { appJson.decodeFromJsonElement<List<SearchEngine>>(response) }
            .getOrElse { return Result.Failure(it) }
        val updated = settings.copy(catalogue = catalogue, catalogueLoaded = true)
        mutableState.value = when (val current = state.value) {
            is Readiness.Ready -> Readiness.Ready(current.state.copy(settings = updated))
            is Readiness.Partial -> Readiness.Partial(current.state.copy(settings = updated))
            Readiness.Loading, Readiness.NotSetUp -> return Result.Failure("Could not load search settings.")
        }
        return Result.Success(catalogue)
    }

    private suspend fun loadPreferences(): Result<Unit, String> = withContext(ioDispatcher) {
        mutableState.value = Readiness.Loading
        val configuration = read().getOrElse {
            mutableState.value = Readiness.Partial(SearchSetupState(error = "Could not load search settings."))
            return@withContext Result.Failure(it)
        }
        val names = captureResult({ it.message ?: "Could not read search engine names." }) { loadDisplayNames() }.getOrElse {
            mutableState.value = Readiness.Partial(SearchSetupState(error = "Could not load search settings."))
            return@withContext Result.Failure(it)
        }
        publish(configuration, names)
        Result.Success(Unit)
    }

    private fun read(): Result<SearchConfiguration, String> = captureResult({ it.message ?: "Could not read search settings." }) {
        if (file.exists()) appJson.decodeFromString(file.readText()) else SearchConfiguration()
    }

    private fun write(configuration: SearchConfiguration, catalogue: List<SearchEngine>): Result<Unit, String> {
        configuration.validate(catalogue).getOrElse { return Result.Failure(it) }
        return captureResult("Could not save search engine settings.") {
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not save search engine settings.")
            val temporary = File(directory, "search.json.tmp")
            temporary.writeText(appJson.encodeToString(configuration))
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            val names = when (val current = state.value) {
                is Readiness.Ready -> current.state.settings.displayNames
                is Readiness.Partial -> current.state.settings?.displayNames.orEmpty()
                Readiness.Loading, Readiness.NotSetUp -> return Result.Failure("Could not load search settings.")
            }
            publish(configuration, names)
            Unit
        }
    }

    private fun publish(configuration: SearchConfiguration, names: Map<String, String>) {
        val previous = when (val current = state.value) {
            is Readiness.Ready -> current.state.settings
            is Readiness.Partial -> current.state.settings ?: SearchSettings()
            Readiness.Loading, Readiness.NotSetUp -> SearchSettings()
        }
        val settings = previous.copy(displayNames = names, engines = configuration.engines.orEmpty(), configuredKeys = configuration.apiKeys.keys)
        val selected = configuration.defaultEngine
        mutableState.value = if (selected != null && selected in settings.engines) Readiness.Ready(SearchPreferences(settings, selected))
            else Readiness.Partial(SearchSetupState(settings))
    }
}
