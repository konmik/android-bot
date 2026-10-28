package com.zoffl.mybot.search

import kotlinx.serialization.Serializable

@Serializable
data class SearchEngine(val id: String, val displayName: String, val enabledByDefault: Boolean, val hasApiKey: Boolean, val requiresKey: Boolean)

@Serializable
internal data class SearchConfiguration(val engines: Set<String>? = null, val apiKeys: Map<String, String> = emptyMap(), val defaultEngine: String? = null) {
    fun validate(catalogue: List<SearchEngine>) {
        val available = catalogue.associateBy { it.id }
        val configured = engines.orEmpty()
        require(defaultEngine == null || defaultEngine in configured) { "Select a configured search engine as default." }
        require(configured.all { it in available }) { "Unknown search engine." }
        require(apiKeys.all { (id, key) -> available[id]?.hasApiKey == true && key.isNotBlank() && key.none(Char::isISOControl) }) { "Invalid search API key." }
        require(configured.none { available.getValue(it).requiresKey && apiKeys[it].isNullOrBlank() }) { "Enter an API key for each selected API engine." }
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
)
