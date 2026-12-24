package com.zoffl.mybot.stateful.search

import android.util.Log
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.search.SearchConfiguration
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

private const val SEARCH_SETTINGS_TIMEOUT_MS = 30_000L

class StoredWebSearch(
    private val store: SearchSettingsStore,
    private val catalogue: SearchEngineCatalogue,
    dispatchers: AppDispatchers,
) {
    private data class LoadedSearch(val configuration: SearchConfiguration, val settings: SearchSettings, val defaultEngine: String?)

    private sealed interface SearchMutation {
        data class Save(val id: String, val apiKey: String, val useAsDefault: Boolean) : SearchMutation
        data class Delete(val id: String) : SearchMutation
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("StoredWebSearch", "Unexpected web search settings failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io + exceptionHandler)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow<SearchState>(Readiness.Loading)
    val state: StateFlow<SearchState> = mutableState.asStateFlow()

    fun findEngine(id: String): SearchEngine? = catalogue.find(id)

    suspend fun load(): Result<Unit, String> = operations.withLock {
        readAndPublishLocked().map {}
    }

    suspend fun loadEngine(id: String, includeApiKey: Boolean): Result<LoadedSearchEngine, UiText> = operations.withLock {
        val loaded = readAndPublishLocked().getOrElse { return@withLock Result.Failure(UiText.Literal(it)) }
        val engine = findEngine(id) ?: return@withLock Result.Failure(UiText.Resource(R.string.search_engine_error_unavailable))
        val apiKey = if (includeApiKey && engine.hasApiKey) loaded.configuration.apiKeys[id].orEmpty() else ""
        Result.Success(LoadedSearchEngine(engine, apiKey))
    }

    suspend fun readApiKey(id: String): Result<String, String> = operations.withLock {
        readAndPublishLocked().map { it.configuration.apiKeys[id].orEmpty() }
    }

    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, UiText> =
        updateSettings(SearchMutation.Save(id, apiKey, useAsDefault))

    suspend fun deleteEngine(id: String): Result<Unit, UiText> = updateSettings(SearchMutation.Delete(id))

    private fun applyMutation(loaded: LoadedSearch, mutation: SearchMutation): Result<SearchConfiguration, UiText> = when (mutation) {
        is SearchMutation.Save -> buildSavedConfiguration(loaded, mutation.id, mutation.apiKey, mutation.useAsDefault)
        is SearchMutation.Delete -> buildDeletedConfiguration(loaded, mutation.id)
    }

    private fun buildSavedConfiguration(
        loaded: LoadedSearch,
        id: String,
        apiKey: String,
        useAsDefault: Boolean,
    ): Result<SearchConfiguration, UiText> {
        val engine = findEngine(id) ?: return Result.Failure(UiText.Resource(R.string.search_validation_unknown_engine))
        val current = loaded.configuration
        return Result.Success(
            current.copy(
                engines = current.engines.orEmpty() + id,
                apiKeys = updatedApiKeys(current.apiKeys, engine, id, apiKey),
                defaultEngine = updatedDefaultEngine(current.defaultEngine, loaded.settings, id, useAsDefault),
            ),
        )
    }

    private fun buildDeletedConfiguration(loaded: LoadedSearch, id: String): Result<SearchConfiguration, UiText> {
        if (findEngine(id) == null) {
            return Result.Failure(UiText.Resource(R.string.search_validation_unknown_engine))
        }
        val current = loaded.configuration
        return Result.Success(
            current.copy(
                engines = current.engines.orEmpty() - id,
                apiKeys = current.apiKeys - id,
                defaultEngine = if (current.defaultEngine == id) replacementSearchEngine(loaded.settings, id)?.id else current.defaultEngine,
            ),
        )
    }

    private fun updatedApiKeys(
        existing: Map<String, String>,
        engine: SearchEngine,
        id: String,
        apiKey: String,
    ): Map<String, String> =
        if (engine.hasApiKey && apiKey.isNotBlank()) existing + (id to apiKey.trim()) else existing - id

    private fun updatedDefaultEngine(
        currentDefault: String?,
        settings: SearchSettings,
        id: String,
        useAsDefault: Boolean,
    ): String? = if (useAsDefault || searchEngineIds(settings).isEmpty()) id else currentDefault

    suspend fun readDefaultEngine(): Result<DefaultSearchEngine, DefaultSearchEngineFailure> = operations.withLock {
        val loaded = readAndPublishLocked().getOrElse {
            return@withLock Result.Failure(DefaultSearchEngineFailure.SettingsUnreadable)
        }
        val selected = loaded.defaultEngine ?: return@withLock Result.Failure(DefaultSearchEngineFailure.DefaultUnavailable)
        Result.Success(DefaultSearchEngine(selected, loaded.configuration.apiKeys[selected]))
    }

    private suspend fun readAndPublishLocked(): Result<LoadedSearch, String> {
        val loaded = store.read().map(::projectSettings).getOrElse { return failedLoad(it) }
        publishSettings(loaded)
        return Result.Success(loaded)
    }

    private fun failedLoad(error: String): Result<Nothing, String> {
        mutableState.update { Readiness.Partial(SearchSetupState.Failed(error)) }
        return Result.Failure(error)
    }

    private suspend fun updateSettings(mutation: SearchMutation): Result<Unit, UiText> {
        currentCoroutineContext().ensureActive()
        var result: Result<Unit, UiText> = Result.Failure(UiText.Resource(R.string.search_settings_error_save))
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(SEARCH_SETTINGS_TIMEOUT_MS) {
                operations.withLock {
                    val read = captureResult({ UiText.Resource(R.string.search_settings_error_load) }) {
                        store.read().fold(
                            onSuccess = { Result.Success(projectSettings(it)) },
                            onFailure = {
                                failedLoad(it)
                                Result.Failure(UiText.Literal(it))
                            },
                        )
                    }.flatMap { it }
                    val current = read.getOrElse { error ->
                        result = Result.Failure(error)
                        return@withLock
                    }
                    val saved = captureResult({ UiText.Resource(R.string.search_settings_error_save) }) {
                        applyMutation(current, mutation).flatMap { writeSettings(it) }
                    }.flatMap { it }
                    publishSettings(saved.getOrElse { current })
                    result = saved.map {}
                }
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Search settings update was cancelled.")
        return result
    }

    private suspend fun writeSettings(configuration: SearchConfiguration): Result<LoadedSearch, UiText> {
        val updated = projectSettings(configuration)
        val ids = searchEngineIds(updated.settings)
        val keys = configuration.apiKeys.filterKeys { findEngine(it) != null }
        configuration.copy(
            engines = ids,
            apiKeys = keys,
            defaultEngine = configuration.defaultEngine?.takeIf { findEngine(it) != null },
        ).validate((ids + keys.keys).mapNotNull(catalogue::find)).getOrElse { return Result.Failure(it) }
        return store.write(configuration).fold(
            onSuccess = { Result.Success(updated) },
            onFailure = { Result.Failure(UiText.Literal(it)) },
        )
    }

    private fun projectSettings(configuration: SearchConfiguration): LoadedSearch {
        val providers = configuration.engines.orEmpty().mapNotNull(catalogue::find)
        val settings = SearchSettings(providers, configuredKeyIds(providers, configuration.apiKeys))
        val selected = selectDefaultEngine(providers, configuration)
        return LoadedSearch(configuration, settings, selected)
    }

    private fun configuredKeyIds(providers: List<SearchEngine>, apiKeys: Map<String, String>): Set<String> =
        providers.mapNotNull { engine -> engine.id.takeIf(apiKeys::containsKey) }.toSet()

    private fun selectDefaultEngine(providers: List<SearchEngine>, configuration: SearchConfiguration): String? {
        val candidate = findConfiguredProvider(providers, configuration.defaultEngine) ?: return null
        return if (isEngineUsable(candidate, configuration.apiKeys)) candidate.id else null
    }

    private fun findConfiguredProvider(providers: List<SearchEngine>, defaultEngine: String?): SearchEngine? =
        providers.firstOrNull { it.id == defaultEngine }

    private fun isEngineUsable(engine: SearchEngine, apiKeys: Map<String, String>): Boolean {
        if (!engine.requiresKey) return true
        val key = apiKeys[engine.id] ?: return false
        return validSearchKey(key)
    }

    private fun publishSettings(loaded: LoadedSearch) {
        mutableState.update {
            if (loaded.defaultEngine == null) Readiness.Partial(SearchSetupState.NeedsDefault(loaded.settings))
            else Readiness.Ready(SearchPreferences(loaded.settings, loaded.defaultEngine))
        }
    }
}
