package com.zoffl.mybot.stateful.search

import com.zoffl.mybot.gateway.search.SearchConfiguration
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.gateway.search.SearchSettingsStore
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

class StoredWebSearch(
    private val store: SearchSettingsStore,
    private val catalogue: SearchEngineCatalogue,
    dispatchers: AppDispatchers,
) {
    private data class LoadedSearch(val configuration: SearchConfiguration, val settings: SearchSettings, val defaultEngine: String?)

    private val stateful: Stateful<SearchState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = Readiness.Loading,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<SearchState> = stateful.state

    fun findEngine(id: String): SearchEngine? = catalogue.find(id)

    suspend fun load(): Result<Unit, String> = readAndPublishSettings().map {}

    suspend fun readApiKey(id: String): Result<String, String> =
        readAndPublishSettings().map { it.configuration.apiKeys[id].orEmpty() }

    suspend fun saveEngine(id: String, apiKey: String, useAsDefault: Boolean): Result<Unit, String> =
        updateSettings { (current, settings) ->
            val engine = findEngine(id) ?: return@updateSettings Result.Failure("Unknown search engine.")
            val keys = if (engine.hasApiKey && apiKey.isNotBlank()) current.apiKeys + (id to apiKey.trim()) else current.apiKeys - id
            Result.Success(current.copy(
                engines = current.engines.orEmpty() + id,
                apiKeys = keys,
                defaultEngine = if (useAsDefault || searchEngineIds(settings).isEmpty()) id else current.defaultEngine,
            ))
        }

    suspend fun deleteEngine(id: String): Result<Unit, String> = updateSettings { (current, settings) ->
        if (findEngine(id) == null) return@updateSettings Result.Failure("Unknown search engine.")
        Result.Success(current.copy(
            engines = current.engines.orEmpty() - id,
            apiKeys = current.apiKeys - id,
            defaultEngine = if (current.defaultEngine == id) (searchEngineIds(settings) - id).firstOrNull() else current.defaultEngine,
        ))
    }

    suspend fun readDefaultEngine(): Result<DefaultSearchEngine, DefaultSearchEngineFailure> {
        val loaded = readAndPublishSettings().getOrElse {
            return Result.Failure(DefaultSearchEngineFailure.SettingsUnreadable)
        }
        val selected = loaded.defaultEngine ?: return Result.Failure(DefaultSearchEngineFailure.DefaultUnavailable)
        return Result.Success(DefaultSearchEngine(selected, loaded.configuration.apiKeys[selected]))
    }

    private suspend fun readAndPublishSettings(): Result<LoadedSearch, String> {
        val loaded = store.read().map(::projectSettings).getOrElse { return failedLoad(it) }
        publishSettings(loaded)
        return Result.Success(loaded)
    }

    private fun failedLoad(error: String): Result<Nothing, String> {
        stateful.update { Readiness.Partial(SearchSetupState(error = error)) }
        return Result.Failure(error)
    }

    private suspend fun updateSettings(transform: (LoadedSearch) -> Result<SearchConfiguration, String>): Result<Unit, String> {
        val current = store.read().map(::projectSettings).getOrElse { return failedLoad(it) }
        val saved = transform(current).flatMap { writeSettings(it) }
        publishSettings(saved.getOrElse { current })
        return saved.map {}
    }

    private suspend fun writeSettings(configuration: SearchConfiguration): Result<LoadedSearch, String> {
        val updated = projectSettings(configuration)
        val ids = searchEngineIds(updated.settings)
        val keys = configuration.apiKeys.filterKeys { findEngine(it) != null }
        configuration.copy(
            engines = ids,
            apiKeys = keys,
            defaultEngine = configuration.defaultEngine?.takeIf { findEngine(it) != null },
        ).validate((ids + keys.keys).mapNotNull(catalogue::find)).getOrElse { return Result.Failure(it) }
        return store.write(configuration).map { updated }
    }

    private fun projectSettings(configuration: SearchConfiguration): LoadedSearch {
        val providers = configuration.engines.orEmpty().mapNotNull(catalogue::find)
        val settings = SearchSettings(providers, providers.mapNotNull { it.id.takeIf(configuration.apiKeys::containsKey) }.toSet())
        val selected = providers.firstOrNull { it.id == configuration.defaultEngine }
            ?.takeIf { !it.requiresKey || configuration.apiKeys[it.id]?.let(::validSearchKey) == true }?.id
        return LoadedSearch(configuration, settings, selected)
    }

    private fun publishSettings(loaded: LoadedSearch) {
        stateful.update {
            if (loaded.defaultEngine == null) Readiness.Partial(SearchSetupState(loaded.settings))
            else Readiness.Ready(SearchPreferences(loaded.settings, loaded.defaultEngine))
        }
    }
}
