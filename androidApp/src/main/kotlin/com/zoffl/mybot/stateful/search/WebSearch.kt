package com.zoffl.mybot.stateful.search

import android.app.Application
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class StoredWebSearch(
    private val app: Application,
    private val ioDispatcher: CoroutineDispatcher,
    private val catalogue: SearchEngineCatalogue,
) {
    private data class LoadedSearch(val configuration: SearchConfiguration, val settings: SearchSettings, val defaultEngine: String?)

    private val mutex = Mutex()
    private val mutableState = MutableStateFlow<SearchState>(Readiness.Loading)
    val state = mutableState.asStateFlow()

    fun findEngine(id: String): SearchEngine? = catalogue.find(id)

    suspend fun load(): Result<Unit, String> = mutex.withLock {
        if (loadedSettings() == null) {
            mutableState.value = Readiness.Loading
            withContext(ioDispatcher) { readCurrent().map {} }
        } else Result.Success(Unit)
    }

    suspend fun readApiKey(id: String): Result<String, String> = mutex.withLock {
        withContext(ioDispatcher) { readCurrent().map { it.configuration.apiKeys[id].orEmpty() } }
    }

    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, String> = mutex.withLock {
        withContext(ioDispatcher) {
            val (current, settings) = readCurrent().getOrElse { return@withContext Result.Failure(it) }
            val engine = findEngine(id) ?: return@withContext Result.Failure("Unknown search engine.")
            val keys = if (engine.hasApiKey && apiKey.isNotBlank()) current.apiKeys + (id to apiKey.trim()) else current.apiKeys - id
            write(current.copy(engines = current.engines.orEmpty() + id, apiKeys = keys,
                defaultEngine = if (useAsDefault || settings.engines.isEmpty()) id else current.defaultEngine))
        }
    }

    suspend fun deleteEngine(id: String): Result<Unit, String> = mutex.withLock {
        withContext(ioDispatcher) {
            val (current, settings) = readCurrent().getOrElse { return@withContext Result.Failure(it) }
            if (findEngine(id) == null) return@withContext Result.Failure("Unknown search engine.")
            write(current.copy(engines = current.engines.orEmpty() - id, apiKeys = current.apiKeys - id,
                defaultEngine = if (current.defaultEngine == id) (settings.engines - id).firstOrNull() else current.defaultEngine))
        }
    }

    suspend fun defaultEngineConfiguration(): Result<JsonObject, DeviceError> = mutex.withLock {
        val loaded = withContext(ioDispatcher) { readCurrent() }.getOrElse {
            return@withLock Result.Failure(DeviceError("search_failed", "Could not read search settings."))
        }
        val selected = loaded.defaultEngine
            ?: return@withLock Result.Failure(DeviceError("search_not_configured", "Select a default search engine in Web search settings."))
        Result.Success(buildJsonObject {
            put("engine", selected)
            loaded.configuration.apiKeys[selected]?.let { put("apiKey", it) }
        })
    }

    private fun loadedSettings(): SearchSettings? = when (val current = state.value) {
        is Readiness.Ready -> current.state.settings
        is Readiness.Partial -> current.state.settings
        Readiness.Loading, Readiness.NotSetUp -> null
    }

    private fun readCurrent(): Result<LoadedSearch, String> {
        val configuration = captureResult("Could not load search settings.") {
            val file = File(app.noBackupFilesDir, "search.json")
            if (file.exists()) appJson.decodeFromString<SearchConfiguration>(file.readText()) else SearchConfiguration()
        }.getOrElse { return failedLoad(it) }
        return Result.Success(publish(configuration, settingsFor(configuration)))
    }

    private fun failedLoad(error: String): Result<Nothing, String> {
        mutableState.value = Readiness.Partial(SearchSetupState(error = error))
        return Result.Failure(error)
    }

    private fun write(configuration: SearchConfiguration): Result<Unit, String> {
        val settings = settingsFor(configuration)
        val keys = configuration.apiKeys.filterKeys { findEngine(it) != null }
        configuration.copy(engines = settings.engines,
            apiKeys = keys,
            defaultEngine = configuration.defaultEngine?.takeIf { findEngine(it) != null })
            .validate((settings.engines + keys.keys).mapNotNull(catalogue::find)).getOrElse { return Result.Failure(it) }
        return captureResult("Could not save search engine settings.") {
            val directory = app.noBackupFilesDir
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not save search engine settings.")
            val temporary = File(directory, "search.json.tmp")
            temporary.writeText(appJson.encodeToString(configuration))
            Files.move(temporary.toPath(), File(directory, "search.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            publish(configuration, settings)
        }.map {}
    }

    private fun settingsFor(configuration: SearchConfiguration): SearchSettings {
        val providers = configuration.engines.orEmpty().mapNotNull(catalogue::find)
        val ids = providers.map(SearchEngine::id).toSet()
        return SearchSettings(providers, ids, configuration.apiKeys.keys.intersect(ids))
    }

    private fun publish(configuration: SearchConfiguration, settings: SearchSettings): LoadedSearch {
        val selected = settings.providers.firstOrNull { it.id == configuration.defaultEngine }
            ?.takeIf { !it.requiresKey || configuration.apiKeys[it.id]?.let(::validSearchKey) == true }?.id
        mutableState.value = if (selected == null) Readiness.Partial(SearchSetupState(settings))
            else Readiness.Ready(SearchPreferences(settings, selected))
        return LoadedSearch(configuration, settings, selected)
    }
}
