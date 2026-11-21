package com.zoffl.mybot.stateful.search

import android.app.Application
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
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

class StoredWebSearch(
    private val app: Application,
    private val ioDispatcher: CoroutineDispatcher,
    private val catalogue: SearchEngineCatalogue,
) {
    private data class LoadedSearch(val configuration: SearchConfiguration, val settings: SearchSettings, val defaultEngine: String?)

    private val settingsFileMutex = Mutex()
    private val mutableState = MutableStateFlow<SearchState>(Readiness.Loading)
    val state = mutableState.asStateFlow()

    fun findEngine(id: String): SearchEngine? = catalogue.find(id)

    suspend fun load(): Result<Unit, String> {
        if (loadedSettings() != null) return Result.Success(Unit)
        return withContext(ioDispatcher) {
            settingsFileMutex.withLock {
                if (loadedSettings() != null) return@withLock Result.Success(Unit)
                mutableState.value = Readiness.Loading
                readAndPublishSettings().map {}
            }
        }
    }

    suspend fun readApiKey(id: String): Result<String, String> = withContext(ioDispatcher) {
        settingsFileMutex.withLock { readAndPublishSettings().map { it.configuration.apiKeys[id].orEmpty() } }
    }

    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, String> =
        updateSettings { (current, settings) ->
            val engine = findEngine(id) ?: return@updateSettings Result.Failure("Unknown search engine.")
            val keys = if (engine.hasApiKey && apiKey.isNotBlank()) current.apiKeys + (id to apiKey.trim()) else current.apiKeys - id
            Result.Success(current.copy(engines = current.engines.orEmpty() + id, apiKeys = keys,
                defaultEngine = if (useAsDefault || settings.engines.isEmpty()) id else current.defaultEngine))
        }

    suspend fun deleteEngine(id: String): Result<Unit, String> = updateSettings { (current, settings) ->
        if (findEngine(id) == null) return@updateSettings Result.Failure("Unknown search engine.")
        Result.Success(current.copy(engines = current.engines.orEmpty() - id, apiKeys = current.apiKeys - id,
            defaultEngine = if (current.defaultEngine == id) (settings.engines - id).firstOrNull() else current.defaultEngine))
    }

    suspend fun readDefaultEngine(): Result<DefaultSearchEngine, DefaultSearchEngineFailure> = withContext(ioDispatcher) {
        settingsFileMutex.withLock {
            val loaded = readAndPublishSettings().getOrElse {
                return@withLock Result.Failure(DefaultSearchEngineFailure.SettingsUnreadable)
            }
            val selected = loaded.defaultEngine
                ?: return@withLock Result.Failure(DefaultSearchEngineFailure.DefaultUnavailable)
            Result.Success(DefaultSearchEngine(selected, loaded.configuration.apiKeys[selected]))
        }
    }

    private fun loadedSettings(): SearchSettings? = when (val current = state.value) {
        is Readiness.Ready -> current.state.settings
        is Readiness.Partial -> current.state.settings
        Readiness.Loading, Readiness.NotSetUp -> null
    }

    private fun readAndPublishSettings(): Result<LoadedSearch, String> {
        val loaded = readSettings().getOrElse { return failedLoad(it) }
        publishSettings(loaded)
        return Result.Success(loaded)
    }

    private fun readSettings(): Result<LoadedSearch, String> =
        captureResult("Could not load search settings.") {
            val file = File(app.noBackupFilesDir, "search.json")
            if (file.exists()) appJson.decodeFromString<SearchConfiguration>(file.readText()) else SearchConfiguration()
        }.map(::projectSettings)

    private fun failedLoad(error: String): Result<Nothing, String> {
        mutableState.value = Readiness.Partial(SearchSetupState(error = error))
        return Result.Failure(error)
    }

    private suspend fun updateSettings(update: (LoadedSearch) -> Result<SearchConfiguration, String>): Result<Unit, String> =
        withContext(ioDispatcher) {
            settingsFileMutex.withLock {
                val current = readSettings().getOrElse { return@withLock failedLoad(it) }
                val saved = update(current).flatMap(::writeSettings)
                publishSettings(saved.getOrElse { current })
                saved.map {}
            }
        }

    private fun writeSettings(configuration: SearchConfiguration): Result<LoadedSearch, String> {
        val updated = projectSettings(configuration)
        val keys = configuration.apiKeys.filterKeys { findEngine(it) != null }
        configuration.copy(engines = updated.settings.engines,
            apiKeys = keys,
            defaultEngine = configuration.defaultEngine?.takeIf { findEngine(it) != null })
            .validate((updated.settings.engines + keys.keys).mapNotNull(catalogue::find)).getOrElse { return Result.Failure(it) }
        return captureResult("Could not save search engine settings.") {
            val directory = app.noBackupFilesDir
            if (!directory.isDirectory && !directory.mkdirs()) return Result.Failure("Could not save search engine settings.")
            val temporary = File(directory, "search.json.tmp")
            temporary.writeText(appJson.encodeToString(configuration))
            Files.move(temporary.toPath(), File(directory, "search.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            updated
        }
    }

    private fun projectSettings(configuration: SearchConfiguration): LoadedSearch {
        val providers = configuration.engines.orEmpty().mapNotNull(catalogue::find)
        val settings = SearchSettings(providers, providers.mapNotNull { it.id.takeIf(configuration.apiKeys::containsKey) }.toSet())
        val selected = providers.firstOrNull { it.id == configuration.defaultEngine }
            ?.takeIf { !it.requiresKey || configuration.apiKeys[it.id]?.let(::validSearchKey) == true }?.id
        return LoadedSearch(configuration, settings, selected)
    }

    private fun publishSettings(loaded: LoadedSearch) {
        mutableState.value = if (loaded.defaultEngine == null) Readiness.Partial(SearchSetupState(loaded.settings))
            else Readiness.Ready(SearchPreferences(loaded.settings, loaded.defaultEngine))
    }
}
