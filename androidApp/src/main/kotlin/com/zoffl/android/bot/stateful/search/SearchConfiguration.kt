package com.zoffl.android.bot.stateful.search

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.search.SearchConfiguration
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText

fun SearchConfiguration.validate(catalogue: List<SearchEngine>): Result<Unit, UiText> {
    val available = indexCatalogue(catalogue)
    val configured = engines.orEmpty()
    if (hasUnconfiguredDefault(defaultEngine, configured)) {
        return Result.Failure(UiText.Resource(R.string.search_validation_select_default))
    }
    if (hasUnknownEngine(configured, available)) {
        return Result.Failure(UiText.Resource(R.string.search_validation_unknown_engine))
    }
    return validateKeys(configured, apiKeys, available)
}

private fun indexCatalogue(catalogue: List<SearchEngine>): Map<String, SearchEngine> =
    catalogue.associateBy(SearchEngine::id)

private fun validateKeys(
    configured: Collection<String>,
    apiKeys: Map<String, String>,
    available: Map<String, SearchEngine>,
): Result<Unit, UiText> {
    if (hasInvalidApiKey(apiKeys, available)) {
        return Result.Failure(UiText.Resource(R.string.search_validation_invalid_key))
    }
    if (hasMissingRequiredKey(configured, apiKeys, available)) {
        return Result.Failure(UiText.Resource(R.string.search_validation_missing_key))
    }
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

fun replacementSearchEngine(settings: SearchSettings, removedId: String): SearchEngine? =
    settings.providers.firstOrNull { it.id != removedId }

data class SearchPreferences(val settings: SearchSettings, val defaultEngine: String)

sealed interface SearchSetupState {
    data class NeedsDefault(val settings: SearchSettings) : SearchSetupState
    data class Failed(val error: String) : SearchSetupState
}

data class LoadedSearchEngine(
    val engine: SearchEngine,
    val apiKey: String,
)

data class DefaultSearchEngine(val id: String, val apiKey: String?)

enum class DefaultSearchEngineFailure { SettingsUnreadable, DefaultUnavailable }
