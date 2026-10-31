package com.zoffl.mybot.search

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.readiness.Readiness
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
        if (apiKeys.any { (id, key) -> available[id]?.hasApiKey != true || key.isBlank() || key.any(Char::isISOControl) }) return Result.Failure("Invalid search API key.")
        if (configured.any { available.getValue(it).requiresKey && apiKeys[it].isNullOrBlank() }) return Result.Failure("Enter an API key for each selected API engine.")
        return Result.Success(Unit)
    }
}

data class SearchPreferences(
    val catalogue: List<SearchEngine> = emptyList(),
    val displayNames: Map<String, String> = emptyMap(),
    val engines: Set<String> = emptySet(),
    val configuredKeys: Set<String> = emptySet(),
    val defaultEngine: String? = null,
    val loaded: Boolean = false,
    val catalogueLoaded: Boolean = false,
    val error: String? = null,
) {
    val readiness: Readiness<SearchPreferences>
        get() = when {
            !loaded && error == null -> Readiness.Loading
            loaded && defaultEngine != null -> Readiness.Ready(this)
            else -> Readiness.NotSetUp
        }
}
