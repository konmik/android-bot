package com.zoffl.mybot.stateful.search

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlinx.serialization.Serializable

@Serializable
data class SearchEngine(val id: String, val displayName: String, val enabledByDefault: Boolean, val hasApiKey: Boolean, val requiresKey: Boolean)

@Serializable
data class SearchConfiguration(val engines: Set<String>? = null, val apiKeys: Map<String, String> = emptyMap(), val defaultEngine: String? = null) {
    fun validate(catalogue: List<SearchEngine>): Result<Unit, String> {
        val available = catalogue.associateBy { it.id }
        val configured = engines.orEmpty()
        if (defaultEngine != null && defaultEngine !in configured) return Result.Failure("Select a configured search engine as default.")
        if (configured.any { it !in available }) return Result.Failure("Unknown search engine.")
        if (apiKeys.any { (id, key) -> available[id]?.hasApiKey != true || !validSearchKey(key) }) return Result.Failure("Invalid search API key.")
        if (configured.any { available.getValue(it).requiresKey && it !in apiKeys }) return Result.Failure("Enter an API key for each selected API engine.")
        return Result.Success(Unit)
    }
}

fun validSearchKey(key: String): Boolean = key.isNotBlank() && key.none(Char::isISOControl)

typealias SearchState = Readiness<SearchPreferences, SearchSetupState>

data class SearchSettings(
    val providers: List<SearchEngine> = emptyList(),
    val engines: Set<String> = emptySet(),
    val configuredKeys: Set<String> = emptySet(),
) {
    val displayNames: Map<String, String> = providers.associate { it.id to it.displayName }
}

data class SearchPreferences(val settings: SearchSettings, val defaultEngine: String)

data class SearchSetupState(val settings: SearchSettings? = null, val error: String? = null)
