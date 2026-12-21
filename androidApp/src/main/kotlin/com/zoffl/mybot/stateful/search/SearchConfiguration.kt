package com.zoffl.mybot.stateful.search

import com.zoffl.mybot.gateway.search.SearchConfiguration
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result

fun SearchConfiguration.validate(catalogue: List<SearchEngine>): Result<Unit, String> {
    val available = indexCatalogue(catalogue)
    val configured = engines.orEmpty()
    if (hasUnconfiguredDefault(defaultEngine, configured)) return Result.Failure("Select a configured search engine as default.")
    if (hasUnknownEngine(configured, available)) return Result.Failure("Unknown search engine.")
    return validateKeys(configured, apiKeys, available)
}

private fun indexCatalogue(catalogue: List<SearchEngine>): Map<String, SearchEngine> =
    catalogue.associateBy(SearchEngine::id)

private fun validateKeys(
    configured: Collection<String>,
    apiKeys: Map<String, String>,
    available: Map<String, SearchEngine>,
): Result<Unit, String> {
    if (hasInvalidApiKey(apiKeys, available)) return Result.Failure("Invalid search API key.")
    if (hasMissingRequiredKey(configured, apiKeys, available)) return Result.Failure("Enter an API key for each selected API engine.")
    return Result.Success(Unit)
}

private fun hasUnconfiguredDefault(defaultEngine: String?, configured: Collection<String>): Boolean =
    defaultEngine != null && defaultEngine !in configured

private fun hasUnknownEngine(configured: Collection<String>, available: Map<String, SearchEngine>): Boolean =
    configured.any { it !in available }

private fun hasInvalidApiKey(apiKeys: Map<String, String>, available: Map<String, SearchEngine>): Boolean =
    apiKeys.any { (id, key) -> !isValidApiKeyEntry(id, key, available) }

private fun isValidApiKeyEntry(id: String, key: String, available: Map<String, SearchEngine>): Boolean =
    available[id]?.hasApiKey == true && validSearchKey(key)

private fun hasMissingRequiredKey(
    configured: Collection<String>,
    apiKeys: Map<String, String>,
    available: Map<String, SearchEngine>,
): Boolean = configured.any { isMissingRequiredKey(it, apiKeys, available) }

private fun isMissingRequiredKey(
    id: String,
    apiKeys: Map<String, String>,
    available: Map<String, SearchEngine>,
): Boolean = available.getValue(id).requiresKey && id !in apiKeys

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
