package com.zoffl.mybot.gateway.search

import android.content.Context
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.util.appJson

class SearchEngineCatalogue(private val context: Context) {
    fun load(): List<SearchEngine> = context.assets.open("search-providers.json").bufferedReader().use { reader ->
        appJson.decodeFromString<List<String>>(reader.readText()).map { id ->
            checkNotNull(find(id)) { "Unknown bundled search provider: $id" }
        }
    }

    fun find(id: String): SearchEngine? = when (id) {
        "braveapi" -> SearchEngine(id, "Brave Search", false, true, true)
        "tavily" -> SearchEngine(id, "Tavily", false, true, true)
        else -> null
    }
}
