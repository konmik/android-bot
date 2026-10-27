package com.zoffl.mybot.search

import kotlinx.serialization.Serializable

@Serializable
internal data class SearchEngine(val id: String, val enabledByDefault: Boolean, val hasApiKey: Boolean, val requiresKey: Boolean)

@Serializable
internal data class SearchConfiguration(val engines: Set<String>? = null, val apiKeys: Map<String, String> = emptyMap()) {
    fun validate(catalogue: List<SearchEngine>) {
        val available = catalogue.associateBy { it.id }
        require(!engines.isNullOrEmpty()) { "Select at least one search engine." }
        require(engines.all { it in available }) { "Unknown search engine." }
        require(apiKeys.all { (id, key) -> available[id]?.hasApiKey == true && key.isNotBlank() && key.none(Char::isISOControl) }) { "Invalid search API key." }
        require(engines.none { available.getValue(it).requiresKey && apiKeys[it].isNullOrBlank() }) { "Enter an API key for each selected API engine." }
    }
}

internal data class SearchPreferences(
    val catalogue: List<SearchEngine> = emptyList(),
    val engines: Set<String> = emptySet(),
    val configuredKeys: Set<String> = emptySet(),
)
