package com.zoffl.mybot.stateful.search

import com.zoffl.mybot.gateway.search.SearchConfiguration
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result

fun SearchConfiguration.validate(catalogue: List<SearchEngine>): Result<Unit, String> {
    val available = catalogue.associateBy { it.id }
    val configured = engines.orEmpty()
    if (defaultEngine != null && defaultEngine !in configured) return Result.Failure("Select a configured search engine as default.")
    if (configured.any { it !in available }) return Result.Failure("Unknown search engine.")
    if (apiKeys.any { (id, key) -> available[id]?.hasApiKey != true || !validSearchKey(key) }) return Result.Failure("Invalid search API key.")
    if (configured.any { available.getValue(it).requiresKey && it !in apiKeys }) return Result.Failure("Enter an API key for each selected API engine.")
    return Result.Success(Unit)
}

fun validSearchKey(key: String): Boolean = key.isNotBlank() && key.none(Char::isISOControl)

typealias SearchState = Readiness<SearchPreferences, SearchSetupState>

data class SearchSettings(
    val providers: List<SearchEngine> = emptyList(),
    val configuredKeys: Set<String> = emptySet(),
)

fun searchEngineIds(settings: SearchSettings): Set<String> = settings.providers.map(SearchEngine::id).toSet()

data class SearchPreferences(val settings: SearchSettings, val defaultEngine: String)

data class SearchSetupState(val settings: SearchSettings? = null, val error: String? = null)

data class DefaultSearchEngine(val id: String, val apiKey: String?)

enum class DefaultSearchEngineFailure { SettingsUnreadable, DefaultUnavailable }
