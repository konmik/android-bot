package com.zoffl.mybot.search

import kotlinx.serialization.Serializable

enum class SearchEngine(val id: String, val title: String, val requiresKey: Boolean = false) {
    DuckDuckGo("duckduckgo", "DuckDuckGo"),
    Brave("brave", "Brave"),
    BraveApi("braveapi", "Brave API", true),
    Kagi("kagi", "Kagi", true),
}

@Serializable
data class SearchConfiguration(
    val engines: Set<String> = setOf(SearchEngine.DuckDuckGo.id, SearchEngine.Brave.id),
    val apiKeys: Map<String, String> = emptyMap(),
) {
    fun validate() {
        require(engines.isNotEmpty()) { "Select at least one search engine." }
        require(engines.all { id -> SearchEngine.entries.any { it.id == id } }) { "Unknown search engine." }
        require(apiKeys.all { (id, key) -> SearchEngine.entries.any { it.id == id && it.requiresKey } && key.isNotBlank() && key.length <= 4096 && key.none(Char::isISOControl) }) { "Invalid search API key." }
        require(SearchEngine.entries.none { it.id in engines && it.requiresKey && apiKeys[it.id].isNullOrBlank() }) { "Enter an API key for each selected API engine." }
    }
}

data class SearchPreferences(
    val engines: Set<String> = SearchConfiguration().engines,
    val configuredKeys: Set<String> = emptySet(),
)

@Serializable
data class SearchResult(val title: String, val url: String, val summary: String)

fun validateSearchQuery(query: String) {
    require(query.isNotBlank() && query.codePointCount(0, query.length) in 1..128) { "Search requires a query of 1 to 128 characters." }
}
